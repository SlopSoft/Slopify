import io
import json
import subprocess
import unittest
from unittest.mock import Mock, patch

import catalog
import sources
from test_sources import CatalogFixture
from test_worker import test_vault
from worker import Downloader, messages


class MediaTests(CatalogFixture, unittest.TestCase):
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

    @patch("sources.music_release")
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
            release.return_value = (sources.Metadata(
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
