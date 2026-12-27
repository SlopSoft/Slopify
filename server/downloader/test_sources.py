import io
import tempfile
import threading
import time
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch
from urllib.request import Request

import catalog
import sources
import worker
from test_worker import test_vault
from worker import Downloader, messages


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

            transfer = sources.youtube_music_transfer(fetch, root, 6)
            self.assertEqual(next(transfer), (0, 6))
            try:
                self.assertEqual(next(transfer), (3, 6))
            finally:
                finish.set()
            self.assertEqual(list(transfer), [(6, 6), None])

    def test_alternate_stream_keeps_the_selected_format_and_signed_query(self):
        url = "https://rr1---sn-first.googlevideo.com/videoplayback?mn=sn-first%2Csn-next&fvip=3&sig=a%2Bb"
        info = {"url": url, "formats": [{"url": "other"}, {"url": url, "format_id": "251"}]}
        alternate = sources.alternate_stream(info)
        expected = url.replace("rr1---sn-first", "rr3---sn-next")
        self.assertEqual(alternate["url"], expected)
        self.assertEqual(alternate["formats"], [{"url": expected, "format_id": "251"}])
        self.assertEqual(info["formats"][1]["url"], url)
        for invalid in ("sn-next%2Fhost", "sn-next.example", "sn-next%40host", "sn-"):
            bad = url.replace("sn-next", invalid)
            self.assertIsNone(sources.alternate_stream({"url": bad, "formats": [{"url": bad}]}))
        self.assertIsNone(sources.alternate_stream(alternate))
        self.assertIsNone(sources.alternate_stream({}))

    @patch("sources.music_release", return_value=(None, None))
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
                raise sources.StreamDownloadFailed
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

    @patch("sources.music_release", return_value=(None, None))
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


class CatalogFixture:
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


    def audio_variant(self, bitrate, preview=False, codec="mp3"):
        item = Mock(codec=codec, bitrate_in_kbps=bitrate, preview=preview,
                    download_info_url="https://api.music.yandex.net/download")
        item.get_direct_link.return_value = "https://music.storage.yandex.net/get-mp3/test"
        return item


class CatalogTests(CatalogFixture, unittest.TestCase):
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

        with patch.object(downloader, "youtube_music") as youtube_music, patch("sources.yandex_audio", side_effect=audio), \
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

    @patch("sources.music_release")
    def test_youtube_music_skips_yandex_even_for_matching_tracks(self, release):
        release.return_value = (sources.Metadata(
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
        self.assertEqual(parts[3].metadata, messages.TrackMetadata(**vars(release.return_value[0])))
        self.client.search.assert_not_called()
        catalog.Client.assert_not_called()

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
