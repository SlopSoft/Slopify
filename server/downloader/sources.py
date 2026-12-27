import json
import logging
import re
import subprocess
import sys
import tempfile
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import suppress
from dataclasses import dataclass, field
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

import catalog
import media

log = logging.getLogger("slopify.downloader")
MAX_DURATION = 20 * 60
CHUNK_BYTES = 64 * 1024
MAX_COVER_BYTES = 5 * 1024 * 1024
MAX_YANDEX_BYTES = 32 * 1024 * 1024


@dataclass
class Metadata:
    title: str
    artist: str
    album: str
    year: int
    number: int
    artists: list[str] = field(default_factory=list)
    track_artists: list[str] = field(default_factory=list)
    yandex_id: str = ""
    yandex_audio: bool = False


@dataclass
class Source:
    path: Path
    metadata: Metadata
    image: bytes | None
    verified_mp3: bool = False


class StreamDownloadFailed(Exception):
    pass


def label(value, fallback):
    if not isinstance(value, str):
        return fallback
    cleaned = "".join(
        char if char.isprintable() and char not in "/\\" else " " for char in value
    ).strip(" .")
    return cleaned.encode()[:120].decode(errors="ignore").rstrip(" .") or fallback


def title(info):
    return label(info.get("track"), label(info.get("title"), "Без названия"))


def artist_names(values):
    if not isinstance(values, (list, tuple)):
        return []
    return list(dict.fromkeys(name for value in values if (name := label(value, ""))))


def release_credit(performers, album_artists, fallback=""):
    artists = artist_names(album_artists) or performers
    return dict(artist=label(", ".join(artists), fallback), artists=artists,
                track_artists=performers if performers != artists else [])


def artist(info):
    for key in ("artist", "uploader", "channel"):
        if name := label(info.get(key), ""):
            return name
    return "YouTube Music"


def year(info):
    for value in (info.get("release_year"), str(info.get("upload_date"))[:4]):
        if re.fullmatch(r"[0-9]{4}", str(value)) and int(value) > 0:
            return int(value)
    return time.gmtime().tm_year


def music_release(video_id, proxy, root, deadline):
    # Keep optional metadata failures independent of the audio download.
    payload = json.dumps({"video_id": video_id, "proxy": proxy, "limit": MAX_COVER_BYTES}).encode()
    with suppress(subprocess.TimeoutExpired):
        subprocess.run(
            [sys.executable, str(Path(__file__).with_name("music_release.py"))],
            input=payload, cwd=root, env=media.media_environment(), stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL, timeout=min(12, deadline - time.monotonic()),
        )
    path = root / "release.json"
    if not path.exists():
        return None, None
    data = json.loads(path.read_bytes())
    names = artist_names(data["artists"])
    album = label(data["album"], "")
    title = label(data["title"], "")
    if not names or not album or not title or not 1 <= data["number"] <= 32767:
        return None, None
    metadata = Metadata(
        title=title, **release_credit(names, data.get("album_artists")),
        album=album, year=data["year"], number=data["number"],
    )
    image = None
    with suppress(OSError, subprocess.SubprocessError):
        image = catalog.checked_cover((root / "release.jpg").read_bytes(), MAX_COVER_BYTES)
    return metadata, image


def yandex_audio(track, root, active, deadline, limit):
    deadline = min(deadline, time.monotonic() + 30)
    for variant in catalog.audio_variants(track):
        if not active() or time.monotonic() >= deadline:
            break
        # Release partial files before trying another variant.
        with tempfile.TemporaryDirectory(dir=root) as directory:
            source = Path(directory) / "source"
            try:
                if not (yield from catalog.download_audio(variant, source, MAX_YANDEX_BYTES, deadline, active)):
                    continue
                yield None
                audio = media.verified_audio(source, variant.codec, track.duration_ms, deadline, limit)
                if audio and audio.stat().st_size <= limit:
                    return audio.rename(root / "yandex.mp3")
            except Exception as error:
                log.warning("service=downloader Yandex Music variant unavailable error=%s", type(error).__name__)
    return None


def yandex(track_id, album_id, access, root, deadline, active, slots):
    image = None
    metadata = None
    source = None
    try:
        token = access()
        match = catalog.direct_track(catalog.Client(token), track_id, album_id)
        if match and 0 < (match[0].duration_ms or 0) <= MAX_DURATION * 1000:
            track, album, number = match
            names = artist_names(track.artists_name())
            metadata = Metadata(
                title=label(catalog.full_title(track), ""),
                **release_credit(names, album.artists_name() if album.artists else [], ""),
                album=label(catalog.full_title(album), ""),
                year=album.year, number=number, yandex_id=str(track.id),
            )
            image = catalog.cover_bytes(album, MAX_COVER_BYTES)
    except Exception as error:
        log.warning("service=downloader Yandex Music metadata unavailable error=%s", type(error).__name__)
    if metadata:
        try:
            limit = MAX_YANDEX_BYTES - len(image or b"") - CHUNK_BYTES
            with slots:
                source = yield from yandex_audio(track, root, active, deadline, limit)
        except Exception as error:
            log.warning("service=downloader Yandex Music audio unavailable error=%s", type(error).__name__)
    if not source:
        return None
    metadata.yandex_audio = True
    return Source(source, metadata, image, verified_mp3=True)


def alternate_stream(info):
    # YouTube may advertise a second media node for the same signed stream.
    url = urlsplit(info.get("url") or "")
    if url.scheme != "https" or not re.fullmatch(r"rr[0-9]+---sn-[a-z0-9-]+\.googlevideo\.com", url.netloc):
        return None
    params = parse_qs(url.query)
    nodes = params.get("mn", [""])[0].split(",")
    server = params.get("fvip", [""])[0]
    if len(nodes) < 2 or not re.fullmatch(r"[0-9]{1,3}", server):
        return None
    if not re.fullmatch(r"sn-[a-z0-9-]{1,48}", nodes[-1]):
        return None
    host = f"rr{server}---{nodes[-1]}.googlevideo.com"
    if host == url.netloc:
        return None
    stream = url._replace(netloc=host).geturl()
    formats = [dict(f, url=stream) for f in info.get("formats", []) if f.get("url") == info["url"]]
    return dict(info, url=stream, formats=formats) if formats else None


def youtube_music_transfer(fetch, root, total):
    # yt-dlp writes the HTTPS stream to a .part file before renaming it.
    yield 0, total
    with ThreadPoolExecutor(max_workers=1) as executor:
        future = executor.submit(fetch)
        reported = 0
        while not future.done():
            try:
                future.result(timeout=0.2)
            except TimeoutError:
                for path in root.glob("source.*.part"):
                    with suppress(FileNotFoundError):
                        size = path.stat().st_size
                        if size != reported:
                            reported = size
                            yield size, total
        future.result()
    for path in root.glob("source.*"):
        yield path.stat().st_size, total
    yield None


def youtube(video_id, proxy, download, root, deadline, active, slots):
    image = None
    options = (
        "--no-playlist", "--dump-single-json", "--no-progress",
        "--socket-timeout", "10", "--retries", "4", "--extractor-retries", "1",
        "--max-filesize", "64M",
        "--match-filter", f"!is_live & duration > 0 & duration <= {MAX_DURATION}",
        "-f", "bestaudio[protocol=https]/best[protocol=https]",
    )
    info = download(
        *options, "--simulate", "--",
        f"https://music.youtube.com/watch?v={video_id}",
    )
    metadata = Metadata(
        title=title(info), artist=artist(info), year=year(info),
        album=title(info), number=1, artists=artist_names(info.get("artists")),
    )
    if active():
        try:
            release, image = music_release(video_id, proxy, root, deadline)
            if release:
                metadata = release
        except (OSError, ValueError, TypeError, KeyError) as error:
            log.warning("service=downloader YouTube Music metadata unavailable error=%s", type(error).__name__)
    # Reuse the resolved formats instead of extracting the video a second time.
    details = root / "video.json"

    def fetch():
        args = (*options, "--no-simulate", "-o", str(root / "source.%(ext)s"))
        for candidate in (info, alternate_stream(info)):
            if candidate is None:
                continue
            details.write_text(json.dumps(candidate))
            try:
                download(*args, "--load-info-json", str(details))
                return
            except StreamDownloadFailed:
                # Never resume a partial file across nodes or formats.
                for partial in root.glob("source.*"):
                    partial.unlink()
        download(*args, "--", f"https://music.youtube.com/watch?v={video_id}")

    size = info.get("filesize")
    total = size if isinstance(size, int) and 0 < size <= 64 * 1024 * 1024 else 0
    with slots:
        yield from youtube_music_transfer(fetch, root, total)
    sources = list(root.glob("source.*"))
    if len(sources) != 1:
        return None
    return Source(sources[0], metadata, image)
