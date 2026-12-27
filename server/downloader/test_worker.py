import json
import os
import sys
import tempfile
import time
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch
from urllib.parse import parse_qs, urlsplit

import grpc
from cryptography.exceptions import InvalidTag

import lyrics
import music_keys
import music_release
import music_search
import playlists
import sources
import worker
from vault import Vault
from worker import Downloader, messages, proxy_config, run


class AccessLogTests(unittest.TestCase):
    def test_photo_log(self):
        request = messages.ArtistPhotoRequest(artist_id=42, artist="private")
        context = Mock()
        context.code.return_value = None
        with self.assertLogs(worker.log) as logs, worker.rpc_log("ArtistPhoto", request, context):
            pass
        logs.records[0].created = 1797746400.123
        logs.records[0].msecs = 123
        line = worker.LogFormatter().format(logs.records[0])
        self.assertTrue(line.startswith("timestamp=2026-12-20T06:00:00.123Z service=downloader rpc=ArtistPhoto artist_id=42 status=OK "))
        self.assertNotIn("private", line)

    def test_download_fields(self):
        request = messages.DownloadRequest(yandex_id="123", album_id="456")
        self.assertEqual(worker.download_fields(request), " import_key=yandex:123-456")
        request.album_id = "456\nsecret"
        self.assertEqual(worker.download_fields(request), "")

    def test_rpc_status_and_redaction(self):
        downloader = Downloader(None, Mock())
        downloader.google.handle = Mock(return_value=messages.LoginStatus(state="denied"))
        with ThreadPoolExecutor(max_workers=2) as executor:
            server = grpc.server(executor, interceptors=(worker.AccessLog(),))
            worker.service.add_DownloaderServicer_to_server(downloader, server)
            port = server.add_insecure_port("127.0.0.1:0")
            server.start()
            try:
                with grpc.insecure_channel(f"127.0.0.1:{port}") as channel, self.assertLogs(worker.log) as logs:
                    client = worker.service.DownloaderStub(channel)
                    client.GoogleLogin(messages.LoginRequest(action="confirm:secret", session="secret"), timeout=3)
                    with self.assertRaises(grpc.RpcError):
                        list(client.Download(messages.DownloadRequest(video_id="secret"), timeout=3))
            finally:
                server.stop(0).wait()
        self.assertEqual(len(logs.output), 2)
        self.assertIn("rpc=GoogleLogin action=confirm state=denied status=OK duration_ms=", logs.output[0])
        self.assertIn("rpc=Download source=youtube_music status=INVALID_ARGUMENT", logs.output[1])
        self.assertNotIn("secret", str(logs.output))


class LyricsTests(unittest.TestCase):
    @patch.object(lyrics, "fetch")
    def test_prefers_timestamps_and_checks_release(self, fetch):
        track = messages.LyricsRequest(artist="Ёлка", title="Ёлка - Трек", album="Альбом")
        record = dict(artistName="елка", trackName="Трек", albumName="Альбом",
                      duration=110.2, plainLyrics="Строка", syncedLyrics="[00:01.20] Строка")
        fetch.return_value = record
        result = lyrics.lookup(track)
        fetch.assert_called_once_with("Ёлка", "Трек", "Альбом")
        self.assertTrue(result.synced)
        self.assertEqual(result.duration, 110)
        self.assertEqual(result.text, record["syncedLyrics"])
        record["syncedLyrics"] = None
        self.assertEqual(lyrics.lookup(track).text, "Строка")
        record["albumName"] = "Live"
        self.assertFalse(lyrics.lookup(track).text)
        fetch.return_value = None
        self.assertFalse(lyrics.lookup(track).text)
        fetch.side_effect = TimeoutError
        with self.assertRaises(TimeoutError):
            lyrics.lookup(track)


class MusicSearchTests(unittest.TestCase):
    def test_songs_use_music_client_and_keep_metadata(self):
        def column(text):
            return {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": text}]}}}

        item = {"musicResponsiveListItemRenderer": {
            "playlistItemData": {"videoId": "abcdefghijk"},
            "flexColumns": [column("Song"), column("Artist • Album • 2:17")],
        }}
        shelf = {"musicShelfRenderer": {"contents": [item] * 16}}
        response = {"contents": {"tabbedSearchResultsRenderer": {"tabs": [{"tabRenderer": {
            "content": {"sectionListRenderer": {"contents": [shelf]}},
        }}]}}}
        with (
            patch.object(music_search.SongSearch, "_download_ytcfg", return_value={}),
            patch.object(music_search.SongSearch, "_extract_response", return_value=response) as fetch,
        ):
            entries = music_search.songs("A&B #1", "http://proxy.example:3128")
        self.assertEqual(fetch.call_args.kwargs["default_client"], "web_music")
        self.assertEqual(fetch.call_args.kwargs["query"]["query"], "A&B #1")
        self.assertEqual(len(entries), 15)
        request = messages.SearchRequest(query="A&B #1")
        proxy = "http://proxy.example:3128"
        with patch("worker.run", return_value=json.dumps({"entries": entries})) as run:
            results = Downloader(proxy, test_vault()).Search(request, Mock()).results
        self.assertEqual(json.loads(run.call_args.kwargs["input_data"]), {"proxy": proxy, "query": request.query})
        self.assertEqual(len(results), 1)
        self.assertEqual(results[0], messages.SearchResult(
            video_id="abcdefghijk", title="Song", artist="Artist", duration_ms=137000,
        ))

    def test_collection_search_and_proxied_artwork(self):
        channel = "UC" + "a" * 22

        def link(key):
            return {"navigationEndpoint": {"browseEndpoint": {"browseId": key}}}

        def column(name, key):
            return {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": name, **link(key)}]}}}

        def row(key, title):
            images = [{"url": "https://lh3.googleusercontent.com/person=w60-h60-p-l90-rj"}]
            return {"musicResponsiveListItemRenderer": {
                **link(key), "flexColumns": [column(title, ""), column("Artist", channel)],
                "thumbnail": {"musicThumbnailRenderer": {"thumbnail": {"thumbnails": images}}},
            }}

        shelf = {"musicShelfRenderer": {"contents": [row(channel, "Artist"), row("MPRE1", "Album"), row("../bad", "Bad")]}}
        page = {"contents": {"tabbedSearchResultsRenderer": {"tabs": [{"tabRenderer": {
            "content": {"sectionListRenderer": {"contents": [shelf]}},
        }}]}}}
        proxy = "http://proxy.example:3128"
        with patch("music_search.music_api") as api:
            api.return_value.return_value = page
            items = music_search.collections("Artist", proxy, "artists")
        self.assertEqual([c["id"] for c in items], [channel, "MPRE1"])
        self.assertEqual(items[1]["artist"], "Artist")
        service = Downloader(proxy, test_vault())
        with patch("worker.run", return_value=json.dumps({"collections": items})):
            response = service.Search(messages.SearchRequest(query="Artist", kind="all"), Mock())
        self.assertEqual(response.collections[0].browse_id, channel)
        with patch("worker.YoutubeDL") as client:
            ydl = client.return_value.__enter__.return_value
            ydl.urlopen.return_value.__enter__.return_value.read.return_value = b"\xff\xd8\xffimage"
            service.Thumbnail(messages.ThumbnailRequest(browse_id=channel), Mock())
            ydl.urlopen.assert_called_once_with("https://lh3.googleusercontent.com/person=w600-h600-c-l90-rj")
            self.assertEqual(client.call_args.args[0]["proxy"], proxy)

    def test_artist_expands_top_songs_and_falls_back_to_preview(self):
        def page(shelf):
            section = {"sectionListRenderer": {"contents": [shelf]}}
            return {"contents": {"singleColumnBrowseResultsRenderer": {"tabs": [{"tabRenderer": {"content": section}}]}}}

        artist = page({"musicShelfRenderer": {"contents": ["preview"],
                       "bottomEndpoint": {"browseEndpoint": {"browseId": "VL123", "params": "p"}}}})
        fetch = Mock(return_value=page({"musicPlaylistShelfRenderer": {"contents": list(range(75))}}))
        self.assertEqual(music_search.artist_songs(fetch, artist), list(range(50)))
        fetch.assert_called_once_with("browse", browseId="VL123", params="p")
        fetch.side_effect = music_search.ExtractorError("Unavailable")
        self.assertEqual(music_search.artist_songs(fetch, artist), ["preview"])

    def test_artist_playlist_only_fills_a_missing_release(self):
        title, artist = "Плохие манеры", "Сметана band"
        key = "VLPL5S2j3s2lDU7x3owkkD3S6VJM2F-7FOM3"
        channel = "UCQB9NNm7dgfuGWzBHI86mVw"

        def link(value):
            return {"navigationEndpoint": {"browseEndpoint": {"browseId": value}}}

        item = {**link(key), "title": {"runs": [{"text": f"{artist} - {title} (2020)"}]},
                "subtitle": {"runs": [{"text": artist, **link(channel)}]}}
        shelf = {"musicCarouselShelfRenderer": {"contents": [{"musicTwoRowItemRenderer": item}]}}
        page = {"contents": {"singleColumnBrowseResultsRenderer": {"tabs": [{"tabRenderer": {
            "content": {"sectionListRenderer": {"contents": [shelf]}},
        }}]}}}
        other = dict(id="MPRE1", title=title, artist="Другой")
        album = dict(id="MPRE2", title=title, artist=artist)
        with (
            patch("music_search.songs", return_value=[]),
            patch("music_search.collections", side_effect=lambda q, p, section: albums if section == "albums" else []),
            patch("music_search.search_rows", return_value=[{}]),
            patch("music_search.columns", return_value=[[{"text": title}], [{"text": artist, **link(channel)}]]),
            patch("music_search.music_api") as api,
        ):
            api.return_value.return_value = page
            albums = [other]
            hits = music_search.search(title, "proxy", "all")["collections"]
            self.assertEqual(hits, [dict(id=key, title=title, artist=artist), other])
            albums.append(album)
            self.assertEqual(music_search.search(title, "proxy", "all")["collections"], albums)
            item["subtitle"]["runs"][0]["text"] = "Другой"
            self.assertIsNone(music_search.artist_playlist(title, "proxy"))

    def test_artist_playlist_tracks_and_cover(self):
        key = "VLPL5S2j3s2lDU7x3owkkD3S6VJM2F-7FOM3"
        row = {"musicResponsiveListItemRenderer": {
            "playlistItemData": {"videoId": "qBXD2QrXmfI"},
            "flexColumns": [{"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Song"}]}}}],
        }}
        shelf = {"musicPlaylistShelfRenderer": {"contents": [row]}}
        album = {"secondaryContents": {"sectionListRenderer": {"contents": [shelf]}}}
        with patch("music_search.music_api") as api, patch("music_search.album_header", return_value={}):
            api.return_value.return_value = {"contents": {"twoColumnBrowseResultsRenderer": album}}
            ie = Mock()
            ie._get_text.return_value = "3:28"
            self.assertEqual(music_search.tracks(ie, key)[0]["duration"], 208)
            self.assertEqual(music_search.collection_cover(ie, key), "https://i.ytimg.com/vi/qBXD2QrXmfI/mqdefault.jpg")

    def test_partial_search_keeps_other_sections(self):
        with (
            patch("music_search.songs", return_value=[{"id": "abcdefghijk"}]),
            patch("music_search.artist_playlist", side_effect=music_search.ExtractorError("Unavailable")),
            patch("music_search.collections", side_effect=music_search.ExtractorError("Unavailable")),
        ):
            self.assertEqual(music_search.search("Artist", "proxy", "all")["entries"], [{"id": "abcdefghijk"}])


class ReleaseTests(unittest.TestCase):
    def test_release_uses_song_credits_and_counts_tracks_across_discs(self):
        def link(text, key):
            return {"text": text, "navigationEndpoint": {"browseEndpoint": {"browseId": key}}}

        def text(value):
            return {"runs": [{"text": value}]}

        def shelf(item):
            return {"musicShelfRenderer": {"contents": [{"musicResponsiveListItemRenderer": item}]}}

        song = {
            "videoId": "abcdefghijk", "title": text("Song"),
            "longBylineText": {"runs": [link("First", "UC1"), link("Second", "UC2"), link("Release", "MPRE1")]},
        }
        queue = {"playlistPanelRenderer": {"contents": [{"playlistPanelVideoRenderer": song}]}}
        tab = {"tabRenderer": {"content": {"musicQueueRenderer": {"content": queue}}}}
        response = {"contents": {"singleColumnMusicWatchNextResultsRenderer": {
            "tabbedRenderer": {"watchNextTabbedResultsRenderer": {"tabs": [tab]}},
        }}}
        header = {"title": text("Release"), "subtitle": text("2024"),
                  "straplineTextOne": {"runs": [link("First", "UC1")]}}
        section = {"sectionListRenderer": {"contents": [{"musicResponsiveHeaderRenderer": header}]}}
        item = {"menu": {"menuRenderer": {"items": [{"menuNavigationItemRenderer": link("", "MPTCabcdefghijk")}]}}}
        discs = [shelf({"playlistItemData": {"videoId": "other"}}), shelf(item)]
        album = {"tabs": [{"tabRenderer": {"content": section}}],
                 "secondaryContents": {"sectionListRenderer": {"contents": discs}}}
        ie = music_release.YoutubeMusicSearchURLIE()
        with (
            patch.object(ie, "_download_ytcfg", return_value={}),
            patch.object(ie, "generate_api_headers", return_value={}),
            patch.object(ie, "_extract_response", side_effect=[response, {"contents": {"twoColumnBrowseResultsRenderer": album}}]),
        ):
            self.assertEqual(music_release.release(ie, "abcdefghijk"), {
                "title": "Song", "artists": ["First", "Second"], "album_artists": ["First"], "album": "Release",
                "number": 2, "year": 2024, "cover": None,
            })
        item.update(playlistItemData={"videoId": "other_video"},
                    flexColumns=[{"musicResponsiveListItemFlexColumnRenderer": {"text": text("Song")}}],
                    fixedColumns=[{"musicResponsiveListItemFixedColumnRenderer": {"text": text("3:28")}}])
        with patch("music_search.music_api") as api:
            api.return_value.return_value = {"contents": {"twoColumnBrowseResultsRenderer": album}}
            self.assertEqual(music_search.tracks(ie, "MPRE1"), [
                {"id": "abcdefghijk", "title": "Song", "artist": "First", "duration": 208},
            ])
        self.assertIsNone(music_release.track_number(album, "not-found"))
        discs.append(shelf({"playlistItemData": {"videoId": "abcdefghijk"}}))
        self.assertIsNone(music_release.track_number(album, "abcdefghijk"))

    def test_artist_photo_requires_matching_credited_channel(self):
        channel = "UC" + "x" * 22
        link = {"text": "Artist", "navigationEndpoint": {"browseEndpoint": {"browseId": channel}}}
        song = {"videoId": "abcdefghijk", "longBylineText": {"runs": [link]}}
        queue = {"playlistPanelRenderer": {"contents": [{"playlistPanelVideoRenderer": song}]}}
        tab = {"tabRenderer": {"content": {"musicQueueRenderer": {"content": queue}}}}
        response = {"contents": {"singleColumnMusicWatchNextResultsRenderer": {
            "tabbedRenderer": {"watchNextTabbedResultsRenderer": {"tabs": [tab]}},
        }}}
        images = [{"url": "https://lh3.googleusercontent.com/person=w480-h280-l90-rj"}]
        header = {"title": {"runs": [{"text": "Artist"}]},
                  "thumbnail": {"musicThumbnailRenderer": {"thumbnail": {"thumbnails": images}}}}
        ie = music_release.YoutubeMusicSearchURLIE()
        with (
            patch.object(ie, "_download_ytcfg", return_value={}),
            patch.object(ie, "generate_api_headers", return_value={}),
            patch.object(ie, "_extract_response", side_effect=[
                response, {"header": {"musicImmersiveHeaderRenderer": header}}, response,
            ]) as fetch,
        ):
            self.assertEqual(music_release.release(ie, "abcdefghijk", "Artist"),
                             "https://lh3.googleusercontent.com/person=w600-h600-c-l90-rj")
            self.assertEqual(fetch.call_args.kwargs["query"], {"browseId": channel})
            self.assertIsNone(music_release.release(ie, "abcdefghijk", "Other"))

    def test_cover_only_uses_album_art_from_known_hosts(self):
        images = [{"url": "https://yt3.googleusercontent.com.example.org/test=w544-h544-l90-rj"}]
        header = {"thumbnail": {"musicThumbnailRenderer": {"thumbnail": {"thumbnails": images}}}}
        self.assertIsNone(music_release.cover_url(header))
        images.append({"url": "https://yt3.googleusercontent.com/art=w544-h544-l90-rj"})
        self.assertEqual(music_release.cover_url(header), "https://yt3.googleusercontent.com/art=w600-h600-l90-rj")


class ProxyTests(unittest.TestCase):
    def test_socks5_uses_proxy_dns(self):
        proxy = proxy_config("socks5://user:p%40ss@proxy.example:1080")
        self.assertEqual(proxy, "socks5h://user:p%40ss@proxy.example:1080")

    def test_thumbnail_uses_only_the_configured_proxy(self):
        proxy = "socks5h://proxy.example:1080"
        request = messages.ThumbnailRequest(video_id="TestVideo_1")
        jpeg = b"\xff\xd8\xffthumbnail"
        with patch("worker.YoutubeDL") as ydl:
            downloader = ydl.return_value.__enter__.return_value
            response = downloader.urlopen.return_value.__enter__.return_value
            response.read.return_value = jpeg
            self.assertEqual(Downloader(proxy, test_vault()).Thumbnail(request, Mock()).jpeg, jpeg)
        self.assertEqual(ydl.call_args.args[0]["proxy"], proxy)
        downloader.urlopen.assert_called_once_with("https://i.ytimg.com/vi/TestVideo_1/mqdefault.jpg")

    def test_missing_proxy_does_not_start_yt_dlp(self):
        with patch("worker.run") as launch:
            context = Mock()
            context.abort.side_effect = RuntimeError
            with self.assertRaises(RuntimeError):
                Downloader(None, test_vault()).youtube_music(context, time.monotonic() + 5)
            context.abort.assert_called_once_with(
                grpc.StatusCode.FAILED_PRECONDITION, "YouTube Music proxy is not configured",
            )
            launch.assert_not_called()

    def test_inherited_proxy_environment_cannot_override_explicit_proxy(self):
        context = Mock()
        context.time_remaining.return_value = None
        with patch.dict(os.environ, {"NO_PROXY": "*", "https_proxy": "http://other-proxy:80"}):
            output = run(
                context, time.monotonic() + 5, sys.executable, "-c",
                "import os; print([key for key in os.environ if key.lower().endswith('_proxy')])",
                capture=True,
            )
        self.assertEqual(output.strip(), b"[]")


def test_vault():
    return Vault({"keys": {"1": os.urandom(32).hex()}})


class GoogleConfigTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.keys = self.root / "music_keys.json"
        self.config = music_keys.update(self.keys, os.getuid(), create=True)
        self.redirect = "https://music.example.org/oauth/google"
        self.web = {
            "client_id": "test.apps.googleusercontent.com",
            "client_secret": "example-secret",
            "redirect_uris": ["https://example.org/other", self.redirect],
            "token_uri": "https://example.org/unused",
        }
        self.enterContext(patch.dict(os.environ, SLOPIFY_MUSIC_KEYS_FILE=str(self.keys)))

    def test_original_export_starts_google_login_without_copying_secrets_to_keys(self):
        original = self.keys.read_bytes()
        export = self.root / "client_secret_test.apps.googleusercontent.com.json"
        export.write_text(json.dumps({"web": self.web}))
        vault = Vault.load()
        pending = playlists.GoogleLogin(vault).handle(messages.LoginRequest(
            account_id=7, session="phone", action="start",
        ))
        fields = parse_qs(urlsplit(pending.user_code).query)
        self.assertEqual(fields["client_id"], [self.web["client_id"]])
        self.assertEqual(fields["redirect_uri"], [self.redirect])
        self.assertNotIn(self.web["client_secret"], pending.user_code)
        self.assertEqual(self.keys.read_bytes(), original)
        music_keys.update(self.keys, os.getuid(), rotate=True)
        self.assertEqual(vault.refresh_keys(), 2)
        self.assertEqual(vault.google["client_secret"], self.web["client_secret"])
        self.assertNotIn("google", json.loads(self.keys.read_bytes()))

    def test_desktop_export(self):
        installed = {**self.web, "redirect_uris": ["http://localhost"]}
        (self.root / "google_oauth.json").write_text(json.dumps({"installed": installed}))
        self.assertEqual(Vault.load().google, {
            "desktop": True, "client_id": self.web["client_id"], "client_secret": self.web["client_secret"],
        })

    def test_named_file_takes_precedence_and_legacy_settings_still_work(self):
        self.assertIsNone(Vault.load().google)
        legacy = {"client_id": "old", "client_secret": "old-secret", "redirect_uri": self.redirect}
        self.keys.write_text(json.dumps({**self.config, "google": legacy}))
        self.assertEqual(Vault.load().google, legacy)
        for name in ("one", "two"):
            (self.root / f"client_secret_{name}.apps.googleusercontent.com.json").write_text("{}")
        with self.assertRaisesRegex(ValueError, "Multiple Google clients"):
            Vault.load()
        (self.root / "google_oauth.json").write_text(json.dumps({"web": self.web}))
        self.assertEqual(Vault.load().google["client_id"], self.web["client_id"])

    def test_rejects_incomplete_exports_and_ambiguous_callbacks(self):
        for data in [
            {"installed": self.web},
            {"web": {**self.web, "client_secret": ""}},
            {"web": {**self.web, "redirect_uris": []}},
            {"web": {**self.web, "redirect_uris": ["http://example.org/oauth/google"]}},
            {"web": {**self.web, "redirect_uris": [self.redirect, "https://other.example.org/oauth/google"]}},
        ]:
            with self.subTest(), self.assertRaises(ValueError):
                (self.root / "google_oauth.json").write_text(json.dumps(data))
                Vault.load()


class VaultTests(unittest.TestCase):
    def test_scheduled_and_manual_rotation_preserve_expired_credentials(self):
        with tempfile.TemporaryDirectory() as root:
            path = Path(root) / "music_keys.json"
            with patch("music_keys.time.time", return_value=100):
                original = music_keys.update(path, os.getuid(), create=True)
            with patch.dict(os.environ, SLOPIFY_MUSIC_KEYS_FILE=str(path), SLOPIFY_TOKEN_ROTATION_DAYS="2"):
                vault = Vault.load()
            worker = Downloader(None, vault)
            old = vault.seal(7, "access", "refresh", 1)
            with patch("music_keys.time.time", return_value=100 + 2 * 86400 - 1):
                self.assertEqual(vault.refresh_keys(), 1)
            with patch("music_keys.time.time", return_value=100 + 2 * 86400):
                self.assertEqual(worker.MusicKeyVersion(messages.KeyRequest(), Mock()).version, 2)
                self.assertEqual(vault.refresh_keys(), 2)
            request = messages.RekeyRequest(account_id=7, credential=old)
            saved = worker.RekeyYandexToken(request, Mock())
            self.assertEqual(saved.key_version, 2)
            self.assertNotEqual(saved.nonce, old.nonce)
            self.assertEqual(saved.expires_at, 1)
            music_keys.update(path, os.getuid(), rotate=True)
            self.assertEqual(vault.refresh_keys(), 3)
            restored = Vault(json.loads(path.read_bytes()))
            for record in (old, saved):
                self.assertEqual(restored.open(7, record), ["access", "refresh"])
            path.write_text(json.dumps(original))
            with self.assertRaises(ValueError):
                vault.refresh_keys()
            self.assertEqual(json.loads(path.read_bytes()), original)

    def test_legacy_key_age_and_invalid_interval(self):
        with tempfile.TemporaryDirectory() as root:
            path = Path(root) / "music_keys.json"
            path.write_text(json.dumps({"keys": {"1": os.urandom(32).hex()}}))
            os.utime(path, (100, 100))
            with patch.dict(os.environ, SLOPIFY_MUSIC_KEYS_FILE=str(path), SLOPIFY_TOKEN_ROTATION_DAYS="0"):
                with self.assertRaises(ValueError):
                    Vault.load()
                del os.environ["SLOPIFY_TOKEN_ROTATION_DAYS"]
                vault = Vault.load()
            with patch("music_keys.time.time", return_value=100 + 90 * 86400):
                self.assertEqual(vault.refresh_keys(), 2)


    def test_authentication(self):
        vault = test_vault()
        record = vault.seal(1, "access-secret", "refresh-secret", 123)
        self.assertNotIn(b"secret", record.SerializeToString())
        self.assertNotEqual(record.nonce, vault.seal(1, "access-secret", "refresh-secret", 123).nonce)
        with self.assertRaises(InvalidTag):
            vault.open(2, record)
        with self.assertRaises(InvalidTag):
            test_vault().open(1, record)
        for field in ("nonce", "encrypted_token"):
            altered = messages.Credential()
            altered.CopyFrom(record)
            data = getattr(altered, field)
            setattr(altered, field, bytes([data[0] ^ 1]) + data[1:])
            with self.assertRaises(InvalidTag):
                vault.open(1, altered)
        record.expires_at += 1
        with self.assertRaises(InvalidTag):
            vault.open(1, record)

    def test_rotation(self):
        keys = {"1": os.urandom(32).hex()}
        first = Vault({"keys": keys})
        record = first.seal(1, "secret", None, 0)
        keys["2"] = os.urandom(32).hex()
        rotated = Vault({"keys": keys}).renew(1, record)
        self.assertEqual(rotated.key_version, 2)
        self.assertNotEqual(record.nonce, rotated.nonce)
        self.assertEqual(Vault({"keys": {"2": keys["2"]}}).open(1, rotated), ["secret", None])

    @patch("vault.build_opener")
    def test_refresh(self, opener):
        vault = test_vault()
        vault.oauth = {"client_id": "id", "client_secret": "app-secret"}
        expired = vault.seal(1, "old", "refresh", 1)
        opener.return_value.open.return_value.__enter__.return_value.read.return_value = (
            b'{"access_token":"new","refresh_token":"next","expires_in":3600}'
        )
        current = vault.renew(1, expired)
        self.assertEqual(vault.open(1, current), ["new", "next"])
        self.assertGreater(current.expires_at, time.time())
        self.assertEqual(vault.renew(1, current), current)
        opener.assert_called_once()


@patch("login.Client")
class LoginTests(unittest.TestCase):
    def setUp(self):
        self.vault = test_vault()
        self.worker = Downloader(None, self.vault)
        clock = patch("login.monotonic", return_value=100)
        self.clock = clock.start()
        self.addCleanup(clock.stop)

    def login(self, action, account=1, session="phone", credential=None):
        request = messages.LoginRequest(
            account_id=account, session=session, action=action, credential=credential,
        )
        return self.worker.YandexLogin(request, Mock())

    def start(self, client, account=1):
        client.return_value.request_device_code.return_value = SimpleNamespace(
            device_code=f"private-{account}", user_code=f"code-{account}", interval=5,
            expires_in=300, verification_url="https://ya.ru/device",
        )
        result = self.login("start", account)
        self.assertEqual(result.user_code, f"code-{account}")
        self.assertNotIn(b"private", result.SerializeToString())

    def test_cancel_and_expiry(self, client):
        self.start(client)
        self.assertEqual(self.login("cancel").state, "idle")
        self.assertEqual(self.login("poll").state, "expired")
        self.start(client)
        self.clock.return_value = 401
        self.assertEqual(self.login("poll").state, "expired")
        client.return_value.poll_device_token.assert_not_called()

    def test_denied(self, client):
        from yandex_music.exceptions import DeviceAuthError

        self.start(client)
        self.clock.return_value = 106
        client.return_value.poll_device_token.side_effect = DeviceAuthError("access_denied")
        self.assertEqual(self.login("poll").state, "denied")

    def test_personal_connections(self, client):
        client.return_value.poll_device_token.side_effect = lambda code: SimpleNamespace(
            access_token=f"token-{code}", expires_in=100,
        )
        self.start(client, 1)
        self.start(client, 2)
        self.assertEqual(self.login("status", session="desktop").state, "busy")
        self.assertEqual(self.login("poll").state, "pending")
        client.return_value.poll_device_token.assert_not_called()
        self.clock.return_value += 6
        records = {}
        for account in [1, 2]:
            result = self.login("poll", account)
            self.assertEqual(result.state, "connected")
            self.assertNotIn(b"token-private", result.SerializeToString())
            records[account] = result.credential
        self.worker = Downloader(None, self.vault)
        self.assertEqual(self.login("status", credential=records[2]).state, "locked")
        self.assertEqual(self.login("status", session="desktop", credential=records[1]).state, "connected")
        with patch("catalog.search_tracks", return_value=[]), patch("catalog.Client") as search_client:
            for account, expected in [(1, "token-private-1"), (2, "token-private-2"), (3, None)]:
                self.worker.SearchYandex(messages.SearchRequest(
                    query="song", account_id=account, credential=records.get(account),
                ), Mock())
                search_client.assert_called_with(expected)
        self.assertEqual(self.login("disconnect", credential=records[1]).state, "idle")
        self.assertEqual(self.login("status", 2, credential=records[2]).state, "connected")
        expired = self.vault.seal(2, "expired", None, 1)
        self.assertEqual(self.login("status", 2, credential=expired).state, "expired")


class PlaylistTests(unittest.TestCase):
    def setUp(self):
        self.vault = test_vault()
        self.vault.google = {
            "client_id": "id", "client_secret": "app-secret", "redirect_uri": "https://example.org/oauth/google",
        }
        self.worker = Downloader(None, self.vault)

    def login(self, action, session="phone"):
        return self.worker.GoogleLogin(messages.LoginRequest(account_id=7, session=session, action=action), Mock())

    @patch("playlists.build_opener")
    def test_desktop_google_login_binds_callback_to_session_state_and_port(self, opener):
        self.vault.google = {"desktop": True, "client_id": "id", "client_secret": "app-secret"}
        self.assertEqual(self.login("status").state, "desktop")
        self.assertEqual(self.login("desktop:80").state, "denied")
        first = self.login("desktop:43210")
        pending = self.login("desktop:43211")
        self.assertNotEqual(first.user_code, pending.user_code)
        fields = parse_qs(urlsplit(pending.user_code).query)
        self.assertEqual(fields["redirect_uri"], ["http://127.0.0.1:43211"])
        state = fields["state"][0]
        action = f"complete:{state}:4/test"
        self.assertEqual(self.login(action, "other").state, "busy")
        self.assertEqual(self.login("complete:wrong:4/test").state, "denied")
        query = messages.CallbackRequest(query=f"state={state}&code=unexpected")
        self.assertEqual(self.worker.GoogleCallback(query, Mock()).state, "denied")
        opener.assert_not_called()
        opener.return_value.open.return_value.__enter__.return_value.read.return_value = json.dumps({
            "scope": playlists.SCOPE, "access_token": "private", "refresh_token": "refresh", "expires_in": 3600,
        }).encode()
        saved = self.login(action)
        self.assertEqual(saved.state, "connected")
        body = parse_qs(opener.return_value.open.call_args.args[1].decode())
        self.assertEqual(body["redirect_uri"], fields["redirect_uri"])
        self.assertEqual(body["code"], ["4/test"])
        self.assertIn("code_verifier", body)
        self.assertEqual(self.login(action).state, "denied")
        self.assertEqual(self.login("disconnect").state, "desktop")
        opener.return_value.open.assert_called_once()

    @patch("playlists.build_opener")
    def test_google_bind_session_exchange_and_rotation(self, opener):
        pending = self.login("start")
        fields = parse_qs(urlsplit(pending.user_code).query)
        self.assertEqual(fields["scope"], [playlists.SCOPE])
        self.assertEqual(fields["code_challenge_method"], ["S256"])
        self.assertNotIn("app-secret", pending.user_code)
        self.assertEqual(self.login("status", "desktop").state, "busy")
        query = messages.CallbackRequest(query="state=" + fields["state"][0] + "&code=auth")
        pin = self.worker.GoogleCallback(query, Mock()).user_code
        self.assertEqual(len(pin), 8)
        self.assertEqual(self.worker.GoogleCallback(query, Mock()).state, "denied")
        self.assertEqual(self.login("confirm:" + pin, "desktop").state, "busy")
        opener.return_value.open.return_value.__enter__.return_value.read.return_value = json.dumps({
            "scope": playlists.SCOPE, "access_token": "private", "refresh_token": "refresh", "expires_in": 3600,
        }).encode()
        saved = self.login("confirm:" + pin)
        self.assertEqual(saved.state, "connected")
        self.assertEqual(self.login("confirm:" + pin).state, "idle")
        with self.assertRaises(InvalidTag):
            self.vault.open(7, saved.credential)
        with self.assertRaises(InvalidTag):
            self.vault.open(8, saved.credential, playlists.YOUTUBE)
        rotated = Vault({"keys": {**self.vault.material, "2": os.urandom(32).hex()}})
        request = messages.RekeyRequest(provider=playlists.YOUTUBE, account_id=7, credential=saved.credential)
        record = Downloader(None, rotated).RekeyYandexToken(request, Mock())
        self.assertEqual(record.key_version, 2)
        self.assertEqual(rotated.open(7, record, playlists.YOUTUBE), ["private", "refresh"])

    @patch("vault.build_opener")
    def test_refresh_google_preserves_refresh_token(self, opener):
        record = self.vault.seal(7, "old", "refresh", 1, playlists.YOUTUBE)
        opener.return_value.open.return_value.__enter__.return_value.read.return_value = (
            b'{"access_token":"new","expires_in":3600}'
        )
        saved = self.vault.renew(7, record, playlists.YOUTUBE)
        self.assertEqual(opener.return_value.open.call_args.args[0], "https://oauth2.googleapis.com/token")
        self.assertEqual(self.vault.open(7, saved, playlists.YOUTUBE), ["new", "refresh"])

    @patch("playlists.build_opener")
    def test_youtube_pages(self, opener):
        read = opener.return_value.open.return_value.__enter__.return_value.read
        read.return_value = json.dumps({"items": [
            {"id": "PL", "snippet": {"title": "List"}, "contentDetails": {"itemCount": 2}},
        ], "nextPageToken": "more"}).encode()
        result = playlists.youtube_page("secret", "", "")
        self.assertEqual(result.next, "more")
        self.assertEqual(result.playlists[0].name, "List")
        request = opener.return_value.open.call_args.args[0]
        self.assertIn("mine=true", request.full_url)
        self.assertEqual(request.get_header("Authorization"), "Bearer secret")
        read.return_value = json.dumps({"items": [
            {"contentDetails": {"videoId": "abcdefghijk"}}, {"contentDetails": {}},
        ]}).encode()
        page = playlists.youtube_page("secret", "PL", "more")
        self.assertEqual(list(page.tracks), ["youtube_music/abcdefghijk"])
        self.assertEqual(page.unavailable, 1)
        self.assertIn("pageToken=more", opener.return_value.open.call_args.args[0].full_url)

    @patch("catalog.Client")
    def test_yandex_likes_use_connected_owner_and_keep_order(self, client):
        account = client.return_value
        account.account_status.return_value.account.uid = 42
        account.users_likes_tracks.return_value = SimpleNamespace(tracks=[
            SimpleNamespace(id="8", album_id="9", track=None),
            SimpleNamespace(id="4", album_id=None, track=None),
            SimpleNamespace(id="5", album_id="6", track=None),
        ])
        page = playlists.yandex_page("secret", "likes")
        account.users_likes_tracks.assert_called_once_with(user_id=42, timeout=5)
        account.users_playlists.assert_not_called()
        self.assertEqual(list(page.tracks), ["yandex/8-9", "yandex/5-6"])
        self.assertEqual(page.unavailable, 1)
        account.users_likes_tracks.return_value = None
        self.assertEqual(list(playlists.yandex_page("secret", "likes").tracks), [])

    @patch("catalog.Client")
    def test_yandex_uses_connected_owner(self, client):
        account = client.return_value
        account.account_status.return_value.account.uid = 42
        account.users_playlists_list.return_value = [SimpleNamespace(kind=3, title="Private", track_count=2)]
        lists = playlists.yandex_page("secret", "").playlists
        self.assertEqual([(item.id, item.name) for item in lists], [("likes", "Мне нравится"), ("3", "Private")])
        account.users_likes_tracks.assert_not_called()
        track = SimpleNamespace(id=5, albums=[SimpleNamespace(id=6)])
        account.users_playlists.return_value = SimpleNamespace(
            tracks=[
                SimpleNamespace(id=5, album_id=None, track=track),
                SimpleNamespace(id=8, album_id="9", track=None),
                SimpleNamespace(id=4, album_id=None, track=None),
            ], track_count=3,
        )
        page = playlists.yandex_page("secret", "3")
        account.users_playlists.assert_called_once_with("3", user_id=42, timeout=5)
        self.assertEqual(list(page.tracks), ["yandex/5-6", "yandex/8-9"])
        self.assertEqual(page.unavailable, 1)


class DownloadStreamTests(unittest.TestCase):
    def setUp(self):
        self.downloader = Downloader("unused", test_vault())
        self.request = messages.DownloadRequest(video_id="TestVideo_1")
        self.context = Mock()
        self.context.abort.side_effect = RuntimeError
        self.context.time_remaining.return_value = None
        self.context.is_active.return_value = True
        self.root = None

    def fetch(self, context, deadline, *args):
        if "--simulate" in args:
            return {"title": "Track", "artist": "Artist"}
        path = Path(args[args.index("-o") + 1].replace("%(ext)s", "wav"))
        self.root = path.parent
        path.write_bytes(b"source")

    def transfer(self):
        return self.downloader.Download(self.request, self.context)

    @patch("sources.music_release", return_value=(None, None))
    def test_limit_rejects_output_before_metadata_and_cleans_up(self, release):
        def oversized(context, deadline, *args):
            with open(args[-1], "wb") as file:
                file.truncate(worker.MAX_AUDIO_BYTES + 1)

        with patch.object(self.downloader, "youtube_music", side_effect=self.fetch), patch("worker.run", side_effect=oversized):
            sent = []
            with self.assertRaises(RuntimeError):
                sent.extend(self.transfer())
        self.assertTrue(all(part.HasField("progress") for part in sent))
        self.assertEqual(self.context.abort.call_args.args[0], grpc.StatusCode.RESOURCE_EXHAUSTED)
        self.assertFalse(self.root.exists())

    @patch("sources.music_release", return_value=(None, None))
    def test_cancel_during_encoding_stops_process_and_cleans_up(self, release):
        process = Mock(pid=42, returncode=-9)
        process.poll.return_value = None

        def cancel(**kwargs):
            self.context.is_active.return_value = False
            self.context.add_callback.call_args.args[0]()
            return None, None

        process.communicate.side_effect = cancel
        with patch.object(self.downloader, "youtube_music", side_effect=self.fetch), \
                patch("worker.subprocess.Popen") as popen, patch("worker.os.killpg") as kill:
            popen.return_value.__enter__.return_value = process
            with self.assertRaises(RuntimeError):
                list(self.transfer())
            kill.assert_called_once_with(42, worker.signal.SIGKILL)
        self.assertFalse(self.root.exists())

    def test_provider_failure_never_logs_token(self):
        vault = Mock()
        vault.access.side_effect = ValueError("private-token")
        request = messages.DownloadRequest(yandex_id="123", album_id="456")
        with self.assertLogs(worker.log) as logs, self.assertRaises(RuntimeError):
            list(Downloader(None, vault).Download(request, self.context))
        self.assertNotIn("private-token", str(logs.output))
        self.assertIn("ValueError", str(logs.output))

    def test_chunks_are_ordered_and_cancellation_removes_temporary_files(self):
        image = b"i" * (worker.CHUNK_BYTES + 1)
        metadata = sources.Metadata("Track", "Artist", "Album", 2026, 1)

        def encode(context, deadline, *args):
            Path(args[-1]).write_bytes(b"a" * (worker.CHUNK_BYTES + 2))

        with patch.object(self.downloader, "youtube_music", side_effect=self.fetch), \
                patch("sources.music_release", return_value=(metadata, image)), patch("worker.run", side_effect=encode):
            parts = list(self.transfer())
            self.assertEqual([p.WhichOneof("part") for p in parts],
                             ["progress"] * 3 + ["metadata", "cover", "cover", "audio", "audio"])
            self.assertEqual([len(p.cover or p.audio) for p in parts[-4:]], [worker.CHUNK_BYTES, 1, worker.CHUNK_BYTES, 2])
            self.assertFalse(self.root.exists())
            transfer = self.transfer()
            for part in transfer:
                if part.HasField("cover"):
                    break
            self.assertTrue(self.root.exists())
            self.context.is_active.return_value = False
            self.assertEqual(list(transfer), [])
            self.assertFalse(self.root.exists())
