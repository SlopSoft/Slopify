import io
import json
import os
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch
from urllib.parse import parse_qs, urlsplit
from urllib.request import Request

import grpc
from cryptography.exceptions import InvalidTag

import catalog
import lyrics
import music_keys
import music_release
import music_search
import playlists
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


class DownloadTests(unittest.TestCase):
    def test_youtube_music_progress_while_file_is_incomplete(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            finish = threading.Event()

            def fetch():
                part = root / "source.m4a.part"
                part.write_bytes(b"abc")
                self.assertTrue(finish.wait(5))
                part.write_bytes(b"abcdef")
                part.rename(root / "source.m4a")

            transfer = worker.youtube_music_transfer(fetch, root, 6)
            self.assertEqual(next(transfer), (0, 6))
            try:
                self.assertEqual(next(transfer), (3, 6))
            finally:
                finish.set()
            self.assertEqual(list(transfer), [(6, 6), None])

    def test_alternate_stream_keeps_the_selected_format_and_signed_query(self):
        url = "https://rr1---sn-first.googlevideo.com/videoplayback?mn=sn-first%2Csn-next&fvip=3&sig=a%2Bb"
        info = {"url": url, "formats": [{"url": "other"}, {"url": url, "format_id": "251"}]}
        alternate = worker.alternate_stream(info)
        expected = url.replace("rr1---sn-first", "rr3---sn-next")
        self.assertEqual(alternate["url"], expected)
        self.assertEqual(alternate["formats"], [{"url": expected, "format_id": "251"}])
        self.assertEqual(info["formats"][1]["url"], url)
        for invalid in ("sn-next%2Fhost", "sn-next.example", "sn-next%40host", "sn-"):
            bad = url.replace("sn-next", invalid)
            self.assertIsNone(worker.alternate_stream({"url": bad, "formats": [{"url": bad}]}))
        self.assertIsNone(worker.alternate_stream(alternate))
        self.assertIsNone(worker.alternate_stream({}))

    @patch("worker.music_release", return_value=(None, None))
    def test_failed_stream_is_resolved_again_without_resuming_partial_audio(self, release):
        def download(_context, _deadline, *args):
            self.assertEqual(args.count("--retries"), 1)
            self.assertEqual(args[args.index("--retries") + 1], "4")
            if "--simulate" in args:
                return {"title": "Track", "artist": "Artist"}
            template = args[args.index("-o") + 1]
            partial = Path(template.replace("%(ext)s", "webm.part"))
            if "--load-info-json" in args:
                partial.write_bytes(b"partial")
                raise worker.StreamDownloadFailed
            self.assertFalse(partial.exists())
            self.assertEqual(args[-1], "https://music.youtube.com/watch?v=TestVideo_1")
            Path(template.replace("%(ext)s", "m4a")).write_bytes(b"source")

        def ffmpeg(_context, _deadline, *args):
            Path(args[-1]).write_bytes(b"audio")

        downloader = Downloader("unused", test_vault())
        with patch.object(downloader, "youtube_music", side_effect=download) as fetch, patch("worker.run", side_effect=ffmpeg):
            parts = list(downloader.Download(messages.DownloadRequest(video_id="TestVideo_1"), Mock()))
        self.assertEqual(fetch.call_count, 3)
        self.assertEqual(parts[-1].audio, b"audio")

    @patch("worker.music_release", return_value=(None, None))
    def test_download_can_return_audio_when_the_thumbnail_is_missing(self, release):
        def download(_context, _deadline, *args):
            if "--simulate" in args:
                self.assertEqual(args[-1], "https://music.youtube.com/watch?v=TestVideo_1")
                self.assertNotIn("--extractor-args", args)
                self.assertEqual(args[args.index("-f") + 1], "bestaudio[protocol=https]/best[protocol=https]")
                return {"title": "Track", "artist": "Artist", "release_year": 2026}
            template = args[args.index("-o") + 1]
            Path(template.replace("%(ext)s", "m4a")).write_bytes(b"source")

        def ffmpeg(_context, _deadline, *args):
            Path(args[-1]).write_bytes(b"audio")

        downloader = Downloader("unused", test_vault())
        with patch.object(downloader, "youtube_music", side_effect=download), patch("worker.run", side_effect=ffmpeg) as run:
            request = messages.DownloadRequest(video_id="TestVideo_1")
            parts = list(downloader.Download(request, Mock()))

        run.assert_called_once()
        args = run.call_args.args
        self.assertNotIn("-b:a", args)
        self.assertEqual(args[args.index("-q:a") + 1], "0")
        release.assert_called_once()
        self.assertEqual(parts, [
            messages.DownloadPart(progress=messages.DownloadProgress()),
            messages.DownloadPart(progress=messages.DownloadProgress(received=6)),
            messages.DownloadPart(progress=messages.DownloadProgress(processing=True)),
            messages.DownloadPart(metadata=messages.TrackMetadata(title="Track", artist="Artist", year=2026, album="Track", number=1)),
            messages.DownloadPart(audio=b"audio"),
        ])


class CatalogTests(unittest.TestCase):
    def setUp(self):
        self.album = SimpleNamespace(
            id=321, title="Release", version=None, year=2025, artists=["NIGYL"], artists_name=lambda: ["NIGYL"],
            cover_uri="avatars.yandex.net/get-music-content/123/abc/%%",
            track_position=SimpleNamespace(volume=1, index=2),
        )
        self.track = SimpleNamespace(
            id="123", title="UNDERTAKER", version=None, duration_ms=180000,
            get_download_info=lambda **kwargs: [], artists_name=lambda: ["NIGYL"], artists=["NIGYL"], albums=[self.album],
        )
        self.info = {"artist": "NIGYL", "track": "Undertaker", "duration": 181}
        self.client = Mock()
        self.client.search.return_value.tracks.results = [self.track]
        client = patch("catalog.Client", return_value=self.client)
        client.start()
        self.addCleanup(client.stop)

    @patch.object(catalog, "fetch_image", return_value=b"photo")
    def test_artist_photo_requires_unique_match_and_real_photo(self, fetch):
        artist = SimpleNamespace(id=9, name="NIGYL", cover=SimpleNamespace(
            type="from-artist-photos", uri="avatars.yandex.net/get-music-content/123/abc/%%"))
        self.track.artists = [artist]
        self.client.artists.return_value = [artist]
        request = messages.ArtistPhotoRequest(artist="NIGYL", title="UNDERTAKER", album="Release")
        downloader = Downloader(None, test_vault())
        self.assertEqual(downloader.ArtistPhoto(request, Mock()).jpeg, b"photo")
        fetch.assert_called_once_with("https://avatars.yandex.net/get-music-content/123/abc/600x600",
                                      worker.MAX_PHOTO_BYTES)
        self.track.artists.append(SimpleNamespace(id=10, name="NIGYL"))
        self.assertFalse(downloader.ArtistPhoto(request, Mock()).jpeg)
        artist.cover.type = "from-album-cover"
        self.assertFalse(catalog.artist_url(artist))

    @patch.object(catalog, "cover_bytes", return_value=b"latest")
    def test_latest_available_artist_release(self, fetch):
        old = SimpleNamespace(year=2010, release_date=None, cover_uri=self.album.cover_uri)
        empty = SimpleNamespace(year=2026, release_date=None, cover_uri=None)
        self.album.release_date = "2025-01-01"
        self.client.artists_direct_albums.return_value.albums = [old, empty, self.album]
        request = messages.ThumbnailRequest(yandex_artist="9")
        self.assertEqual(Downloader(None, test_vault()).Thumbnail(request, Mock()).jpeg, b"latest")
        fetch.assert_called_once_with(self.album, worker.MAX_PHOTO_BYTES)

    def test_search(self):
        result = Downloader(None, test_vault()).SearchYandex(messages.SearchRequest(query="NIGYL"), Mock())
        self.assertEqual(result.tracks[0].id, "123")
        self.assertEqual(result.tracks[0].cover_url, "https://avatars.yandex.net/get-music-content/123/abc/600x600")

    def test_online_search_and_open_collections(self):
        self.album.artists = self.track.artists
        self.album.artists_name = self.track.artists_name
        self.album.volumes = [[self.track]]
        self.client.albums_with_tracks.return_value = self.album
        self.client.artists_tracks.return_value.tracks = [self.track]
        self.client.search.return_value.albums.results = [self.album]
        self.client.search.return_value.artists.results = [SimpleNamespace(id=9, name="NIGYL")]
        downloader = Downloader(None, test_vault())
        results = downloader.SearchYandex(messages.SearchRequest(query="NIGYL", kind="all"), Mock())
        self.assertEqual([t.kind for t in results.tracks], ["artist", "album", "track"])
        for kind, key in [("artist", "9"), ("album", "321")]:
            result = downloader.SearchYandex(messages.SearchRequest(query=key, kind=kind), Mock())
            self.assertEqual(result.tracks[0], results.tracks[-1])

    def test_album_includes_tracks_after_the_first_hundred(self):
        tracks = [SimpleNamespace(**(vars(self.track) | {"id": str(i)})) for i in range(1, 102)]
        self.album.volumes = [tracks[:60], tracks[60:]]
        self.client.albums_with_tracks.return_value = self.album
        request = messages.SearchRequest(query="321", kind="album")
        result = Downloader(None, test_vault()).SearchYandex(request, Mock())
        self.assertEqual([item.id for item in result.tracks], [track.id for track in tracks])

    def test_direct_yandex_download_never_calls_youtube_music(self):
        self.album.cover_uri = None
        self.track.artists_name = lambda: ["A, B", "C"]
        self.album.artists = ["A, B"]
        self.album.artists_name = lambda: ["A, B"]
        self.client.tracks.return_value = [self.track]
        downloader = Downloader(None, test_vault())
        request = messages.DownloadRequest(yandex_id="123", album_id="321")
        context = Mock()
        context.abort.side_effect = RuntimeError

        def audio(_track, root, *_args):
            source = root / "yandex.mp3"
            source.write_bytes(b"mp3")
            yield 3, 3
            return source

        def encode(_context, _deadline, *args):
            self.assertIn("artist=A, B, C", args)
            self.assertIn("album_artist=A, B", args)
            Path(args[-1]).write_bytes(b"tagged")

        with patch.object(downloader, "youtube_music") as youtube_music, patch("worker.yandex_audio", side_effect=audio), \
                patch("worker.run", side_effect=encode):
            parts = list(downloader.Download(request, context))
            self.assertEqual(parts.pop(0).progress.received, 3)
            self.assertEqual(list(parts[0].metadata.artists), ["A, B"])
            self.assertEqual(list(parts[0].metadata.track_artists), ["A, B", "C"])
            self.assertTrue(parts[0].metadata.yandex_audio)
            self.assertEqual(parts[0].metadata.yandex_id, "123")
            self.assertEqual(parts[1].audio, b"tagged")
            request.album_id = "999"
            with self.assertRaises(RuntimeError):
                list(downloader.Download(request, context))
            youtube_music.assert_not_called()

    def test_cover_hosts(self):
        self.album.cover_uri = "music-avatars.music.yandex.net/get-music-content/123/abc/%%"
        self.assertEqual(catalog.cover_url(self.album), "https://music-avatars.music.yandex.net/get-music-content/123/abc/600x600")
        self.album.cover_uri = "avatars.yandex.net.example.org/get-music-content/123/abc/%%"
        self.assertFalse(catalog.cover_url(self.album))

    def test_missing_album_credit_uses_release_instead_of_guests(self):
        release = SimpleNamespace(**vars(self.album))
        self.album.artists = []
        self.client.albums_with_tracks.return_value = release
        self.assertEqual(catalog.release_track(self.client, self.track, self.album), (self.track, release, 2))

    def test_continuous_numbering(self):
        self.album.track_position.volume = 2
        self.client.albums_with_tracks.return_value = SimpleNamespace(
            id=321, volumes=[[SimpleNamespace(id=1)], [SimpleNamespace(id=2), self.track]],
        )
        self.assertEqual(catalog.release_track(self.client, self.track, self.album)[2], 3)

    @patch("worker.music_release")
    def test_youtube_music_skips_yandex_even_for_matching_tracks(self, release):
        release.return_value = (messages.TrackMetadata(
            title="Song", artist="Artist", artists=["Artist"], album="Music release", number=4, year=2024,
        ), None)

        def download(_context, _deadline, *args):
            if "--simulate" in args:
                return self.info
            self.assertNotIn("--write-thumbnail", args)
            Path(args[args.index("-o") + 1].replace("%(ext)s", "m4a")).write_bytes(b"source")
            return self.info

        def ffmpeg(_context, _deadline, *args):
            Path(args[-1]).write_bytes(b"audio")

        downloader = Downloader("unused", test_vault())
        with patch.object(downloader, "youtube_music", side_effect=download), patch("worker.run", side_effect=ffmpeg):
            parts = list(downloader.Download(messages.DownloadRequest(video_id="TestVideo_1"), Mock()))
        self.assertEqual([p.WhichOneof("part") for p in parts], ["progress", "progress", "progress", "metadata", "audio"])
        release.assert_called_once()
        self.assertEqual(parts[3].metadata, release.return_value[0])
        self.client.search.assert_not_called()
        catalog.Client.assert_not_called()

    def audio_variant(self, bitrate, preview=False, codec="mp3"):
        item = Mock(codec=codec, bitrate_in_kbps=bitrate, preview=preview,
                    download_info_url="https://api.music.yandex.net/download")
        item.get_direct_link.return_value = "https://music.storage.yandex.net/get-mp3/test"
        return item

    def import_audio(self, variants, data):
        self.track.get_download_info = Mock(return_value=variants)
        self.track.duration_ms = 3000
        self.album.cover_uri = None
        context = Mock()
        context.time_remaining.return_value = None
        downloader = Downloader("unused", test_vault())

        self.client.tracks.return_value = [self.track]
        context.abort.side_effect = RuntimeError
        with patch.object(downloader, "youtube_music") as fetch, patch("catalog.build_opener") as opener:
            response = io.BytesIO(data)
            response.status = 200
            response.length = None
            opener.return_value.open.return_value = response
            request = messages.DownloadRequest(yandex_id="123", album_id="321")
            parts = [part for part in downloader.Download(request, context) if not part.HasField("progress")]
            opener.assert_called_with(catalog.AudioRedirect)
            fetch.assert_not_called()
        self.assertEqual(parts[0].metadata.yandex_id, "123")
        return parts[0].metadata.yandex_audio, b"".join(part.audio for part in parts)

    def test_audio_redirect_checks_each_destination(self):
        handler = catalog.AudioRedirect()
        request = Request("https://api.music.yandex.net/get-mp3/test")
        target = "https://strm-m9-53.strm.yandex.net/audio"
        redirected = handler.redirect_request(request, None, 308, "", {}, target)
        self.assertEqual(redirected.full_url, target)
        for url in ["http://strm.yandex.net/audio", "https://strm.yandex.net.example.com/audio", "https://127.0.0.1/"]:
            self.assertIsNone(handler.redirect_request(redirected, None, 302, "", {}, url))

    def test_rejects_untrusted_urls_and_short_http_responses(self):
        def rejected(*args):
            with self.assertRaises(StopIteration) as done:
                transfer = catalog.download_audio(*args)
                while True:
                    next(transfer)
            self.assertFalse(done.exception.value)

        item = self.audio_variant(320)
        with tempfile.TemporaryDirectory() as root, patch("catalog.build_opener") as opener:
            args = (item, Path(root) / "audio", 10, time.monotonic() + 5, lambda: True)
            item.get_direct_link.return_value = "https://music.yandex.net.example.com/audio"
            rejected(*args)
            opener.assert_not_called()
            item.get_direct_link.return_value = "https://music.storage.yandex.net/audio"
            for data, length in [(b"small", 8), (b"too much data", None), (b"large", 15)]:
                response = io.BytesIO(data)
                response.status = 200
                response.length = length
                opener.return_value.open.return_value = response
                rejected(*args)

    def test_source_progress_counts_actual_bytes(self):
        for size in (None, 150000):
            with tempfile.TemporaryDirectory() as root, patch("catalog.build_opener") as opener:
                response = io.BytesIO(b"x" * 150000)
                response.status = 200
                response.length = size
                opener.return_value.open.return_value = response
                transfer = catalog.download_audio(
                    self.audio_variant(320), Path(root) / "audio", 200000, time.monotonic() + 5, lambda: True,
                )
                parts = worker.report_transfer(transfer)
                self.assertEqual(next(parts).progress.received, 0)
                update = next(parts).progress
                self.assertEqual((update.received, update.total), (131072, size or 0))
                response.length = 0
                self.assertEqual(next(parts).progress.received, 150000)
                with self.assertRaises(StopIteration) as done:
                    next(parts)
                self.assertTrue(done.exception.value)

    def test_best_full_mp3_is_copied_without_downloading_youtube_music_audio(self):
        low, high, preview = self.audio_variant(128), self.audio_variant(320), self.audio_variant(320, True)
        data = subprocess.check_output([
            "ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=d=3", "-b:a", "320k", "-f", "mp3", "-",
        ])
        expired = self.audio_variant(1000, codec="flac")
        expired.get_direct_link.side_effect = TimeoutError
        selected, audio = self.import_audio([preview, low, high, expired], data)
        expired.get_direct_link.assert_called_once()
        self.assertTrue(selected)
        high.get_direct_link.assert_called_once()
        low.get_direct_link.assert_not_called()
        preview.get_direct_link.assert_not_called()
        self.assertTrue(audio.startswith(b"ID3\x03"))

        def audio_hash(mp3):
            return subprocess.check_output([
                "ffmpeg", "-v", "error", "-i", "-", "-map", "0:a", "-c", "copy", "-f", "hash", "-",
            ], input=mp3)

        self.assertEqual(audio_hash(audio), audio_hash(data))

    def test_non_mp3_audio_is_converted(self):
        for codec, container in [("flac", "flac"), ("aac", "adts")]:
            with self.subTest(codec=codec):
                data = subprocess.check_output([
                    "ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=d=3", "-f", container, "-",
                ])
                selected, audio = self.import_audio([self.audio_variant(900, codec=codec)], data)
                self.assertTrue(selected)
                self.assertTrue(audio.startswith(b"ID3\x03"))

    def test_yandex_rejects_preview_partial_audio_and_unavailable_links(self):
        short = subprocess.check_output([
            "ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=d=1", "-f", "mp3", "-",
        ])
        preview = self.audio_variant(128, True)
        expired = self.audio_variant(320)
        expired.get_direct_link.side_effect = TimeoutError
        unsafe = self.audio_variant(320)
        unsafe.get_direct_link.return_value = "https://music.yandex.net.example.com/audio"
        for item in [preview, self.audio_variant(320), expired, unsafe]:
            with self.subTest(item=item):
                with self.assertRaises(RuntimeError):
                    self.import_audio([item], short)
        preview.get_direct_link.assert_not_called()

    @patch("worker.music_release")
    def test_mp3_tags_and_cover(self, release):
        def download(_context, _deadline, *args):
            if "--simulate" in args:
                return self.info
            path = args[args.index("-o") + 1].replace("%(ext)s", "wav")
            subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=d=1", path], check=True)
            return self.info

        def jpeg(size):
            return subprocess.check_output([
                "ffmpeg", "-v", "error", "-f", "lavfi", "-i", f"color=blue:s={size}",
                "-frames:v", "1", "-f", "mjpeg", "-",
            ])

        context = Mock()
        context.time_remaining.return_value = None
        downloader = Downloader("unused", test_vault())
        with patch.object(downloader, "youtube_music", side_effect=download), patch("catalog.build_opener") as opener:
            response = opener.return_value.open.return_value.__enter__.return_value
            response.read.return_value = jpeg("640x360")
            self.assertIsNone(catalog.cover_bytes(self.album, 100000))
            image = jpeg("600x600")
            release.return_value = (messages.TrackMetadata(
                title="UNDERTAKER", artist="NIGYL", album="Release", year=2025, number=2,
            ), image)
            parts = [part for part in downloader.Download(messages.DownloadRequest(video_id="TestVideo_1"), context)
                     if not part.HasField("progress")]
        self.assertFalse(parts[0].metadata.yandex_id)
        self.assertFalse(parts[0].metadata.yandex_audio)
        release.assert_called_once()
        self.assertEqual(b"".join(p.cover for p in parts), image)
        audio = b"".join(p.audio for p in parts)
        self.assertTrue(audio.startswith(b"ID3\x03"))
        tags = json.loads(subprocess.check_output([
            "ffprobe", "-v", "error", "-show_format", "-of", "json", "-",
        ], input=audio))["format"]["tags"]
        self.assertEqual([tags[k] for k in ("title", "artist", "album", "date", "track")],
                         ["UNDERTAKER", "NIGYL", "Release", "2025", "2"])
        embedded = subprocess.check_output([
            "ffmpeg", "-v", "error", "-i", "-", "-map", "0:v", "-c", "copy", "-f", "mjpeg", "-",
        ], input=audio)
        self.assertEqual(embedded, image)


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
