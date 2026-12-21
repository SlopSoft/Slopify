import json
import logging
import os
import re
import shlex
import signal
import subprocess
import sys
import tempfile
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager, suppress
from pathlib import Path
from threading import BoundedSemaphore, Lock
from urllib.parse import parse_qs, urlsplit

import downloader_pb2 as messages
import downloader_pb2_grpc as service
import grpc
from cryptography.exceptions import InvalidTag
from yt_dlp import YoutubeDL
from yt_dlp.networking.exceptions import HTTPError, RequestError
from yt_dlp.utils import ExtractorError

import catalog
import lyrics
import music_search
import playlists
from login import MusicLogin
from vault import Vault

log = logging.getLogger("slopify.downloader")

MAX_DURATION = 20 * 60
CHUNK_BYTES = 64 * 1024
MAX_PHOTO_BYTES = 512 * 1024
MAX_COVER_BYTES = 5 * 1024 * 1024
MAX_AUDIO_BYTES = 32 * 1024 * 1024
MAX_THUMBNAIL_BYTES = 96 * 1024
VIDEO_ID = re.compile(r"[A-Za-z0-9_-]{11}")
YTDLP = (
    "yt-dlp", "--ignore-config", "--config-locations", "-", "--no-cache-dir",
    "--no-plugin-dirs", "--no-js-runtimes", "--js-runtimes", "node",
)
FFMPEG = ("ffmpeg", "-nostdin", "-v", "error")
MP3 = ("-c:a", "libmp3lame", "-b:a", "192k")


def yandex_audio(track, root, context, deadline, limit):
    deadline = min(deadline, time.monotonic() + 30)
    for variant in catalog.audio_variants(track):
        if not context.is_active() or time.monotonic() >= deadline:
            break
        # Release partial files before trying another variant or falling back to YouTube Music.
        with tempfile.TemporaryDirectory(dir=root) as directory:
            source = Path(directory) / "source"
            try:
                if not (yield from catalog.download_audio(variant, source, MAX_AUDIO_BYTES, deadline, context.is_active)):
                    continue
                yield None
                audio = verified_audio(source, variant.codec, track.duration_ms, deadline, limit)
                if audio and audio.stat().st_size <= limit:
                    return audio.rename(root / "yandex.mp3")
            except Exception as error:
                log.warning("service=downloader Yandex Music variant unavailable error=%s", type(error).__name__)
    return None


def report_transfer(transfer):
    while True:
        try:
            update = next(transfer)
        except StopIteration as result:
            return result.value
        progress = messages.DownloadProgress(processing=True) if update is None else messages.DownloadProgress(
            received=update[0], total=update[1],
        )
        yield messages.DownloadPart(progress=progress)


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


def verified_audio(source, codec, duration_ms, deadline, limit):
    # Decode to count actual samples. A truncated file can still advertise the full duration.
    output = source.with_suffix(".mp3")
    args = ("-f", "mp3") if codec == "mp3" else ("-format_whitelist", "aac,mov,flac")
    if codec == "mp3":
        target = ("-f", "null", "-")
    else:
        bitrate = next(rate for rate in (320, 256, 224, 192, 160) if rate * (duration_ms + 100) // 8 < limit)
        target = ("-c:a", "libmp3lame", "-b:a", f"{bitrate}k", "-fs", str(limit), str(output))
    result = subprocess.run(
        [*FFMPEG, "-xerror", "-protocol_whitelist", "file", *args, "-i", str(source),
         "-map", "0:a:0", "-af", "asetpts=N/SR/TB", "-progress", "pipe:1", *target],
        capture_output=True, timeout=min(15, deadline - time.monotonic()),
    )
    times = re.findall(rb"^out_time_us=(\d+)$", result.stdout, re.MULTILINE)
    if result.returncode or not times or abs(int(times[-1]) - duration_ms * 1000) > 500000:
        return None
    return source if codec == "mp3" else output


def audio_parts(path):
    with path.open("rb") as file:
        while chunk := file.read(CHUNK_BYTES):
            yield messages.DownloadPart(audio=chunk)


def media_environment():
    # urllib consults NO_PROXY even when yt-dlp has an explicit HTTP proxy.
    return {key: value for key, value in os.environ.items() if not key.lower().endswith("_proxy")}


class StreamDownloadFailed(Exception):
    pass


def run(context, deadline, *command, input_data=None, capture=False, retryable=False):
    remaining = deadline - time.monotonic()
    if (rpc_limit := context.time_remaining()) is not None:
        remaining = min(remaining, rpc_limit)
    if remaining <= 0 or not context.is_active():
        context.abort(grpc.StatusCode.DEADLINE_EXCEEDED, "Operation timed out")
    with subprocess.Popen(
        command,
        env=media_environment(),
        stdin=subprocess.PIPE if input_data is not None else subprocess.DEVNULL,
        stdout=subprocess.PIPE if capture else subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
        start_new_session=True,
    ) as process:
        def stop_process():
            if process.poll() is None:
                with suppress(ProcessLookupError):
                    os.killpg(process.pid, signal.SIGKILL)

        if not context.add_callback(stop_process):
            stop_process()
        try:
            output, _ = process.communicate(input=input_data, timeout=remaining)
        except subprocess.TimeoutExpired:
            stop_process()
            context.abort(grpc.StatusCode.DEADLINE_EXCEEDED, "Operation timed out")
        if process.returncode:
            if retryable and context.is_active():
                raise StreamDownloadFailed
            context.abort(grpc.StatusCode.UNAVAILABLE, "YouTube Music or media processing failed")
        return output


def proxy_config(value):
    if not value or any(char.isspace() or not char.isprintable() for char in value):
        return None
    try:
        proxy = urlsplit(value)
        if (
            proxy.scheme not in {"http", "socks4a", "socks5", "socks5h"}
            or not proxy.hostname
            or proxy.port == 0
            or proxy.path not in {"", "/"}
            or proxy.query
            or proxy.fragment
        ):
            return None
    except ValueError:
        return None
    # Keep destination DNS on the proxy for SOCKS5 URLs.
    proxy = proxy._replace(scheme="socks5h" if proxy.scheme == "socks5" else proxy.scheme)
    return proxy.geturl()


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
    for field in ("artist", "uploader", "channel"):
        if name := label(info.get(field), ""):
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
            input=payload, cwd=root, env=media_environment(), stdout=subprocess.DEVNULL,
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
    metadata = messages.TrackMetadata(
        title=title, **release_credit(names, data.get("album_artists")),
        album=album, year=data["year"], number=data["number"],
    )
    image = None
    with suppress(OSError, subprocess.SubprocessError):
        image = catalog.checked_cover((root / "release.jpg").read_bytes(), MAX_COVER_BYTES)
    return metadata, image


class LogFormatter(logging.Formatter):
    converter = time.gmtime

    def __init__(self):
        super().__init__("timestamp=%(asctime)s.%(msecs)03dZ %(message)s", "%Y-%m-%dT%H:%M:%S")


def download_fields(request):
    if request.yandex_id:
        if all(re.fullmatch(r"[0-9]{1,32}", value) for value in (request.yandex_id, request.album_id)):
            return f" import_key=yandex:{request.yandex_id}-{request.album_id}"
    elif VIDEO_ID.fullmatch(request.video_id):
        return f" import_key={request.video_id}"
    return ""


@contextmanager
def rpc_log(method, request, context):
    start = time.monotonic()
    fields = []
    if isinstance(request, messages.LoginRequest):
        action = request.action.partition(":")[0]
        if action not in {"status", "start", "poll", "cancel", "disconnect", "confirm"}:
            action = "invalid"
        fields.append(f" action={action}")
    elif isinstance(request, messages.DownloadRequest):
        fields.append(" source=yandex_music" if request.yandex_id else " source=youtube_music")
        fields.append(download_fields(request))
    elif isinstance(request, messages.ArtistPhotoRequest) and request.artist_id:
        fields.append(f" artist_id={request.artist_id}")
    status = grpc.StatusCode.UNKNOWN
    try:
        yield fields
        status = grpc.StatusCode.OK
    finally:
        if not context.is_active():
            status = grpc.StatusCode.CANCELLED
        status = context.code() or status
        if getattr(request, "account_id", 0):
            fields.append(f" account_id={request.account_id}")
        log.info("service=downloader rpc=%s%s status=%s duration_ms=%d",
                 method, "".join(fields), status.name, (time.monotonic() - start) * 1000)


class AccessLog(grpc.ServerInterceptor):
    def intercept_service(self, continuation, details):
        handler = continuation(details)
        if handler is None:
            log.info("service=downloader rpc=unmatched status=UNIMPLEMENTED duration_ms=0")
            return None

        def unary(request, context):
            with rpc_log(handler.unary_unary.__name__, request, context) as fields:
                response = handler.unary_unary(request, context)
                if isinstance(response, messages.LoginStatus):
                    states = {"invalid", "busy", "idle", "locked", "connected", "expired",
                              "unavailable", "denied", "pending", "disabled"}
                    state = response.state if response.state in states else "unknown"
                    fields.append(f" state={state}")
                return response

        def stream(request, context):
            with rpc_log(handler.unary_stream.__name__, request, context):
                yield from handler.unary_stream(request, context)

        if handler.response_streaming:
            return handler._replace(unary_stream=stream)
        return handler._replace(unary_unary=unary)


class Downloader(service.DownloaderServicer):
    def __init__(self, proxy, vault):
        self.vault = vault
        self.proxy = proxy
        self.google = playlists.GoogleLogin(vault)
        self.artwork = {}
        self.artwork_lock = Lock()
        self.logins = {}
        self.logins_lock = Lock()
        self.yandex_downloads = BoundedSemaphore(2)
        self.youtube_music_downloads = BoundedSemaphore(2)

    def Lyrics(self, request, context):
        try:
            return lyrics.lookup(request)
        except Exception:
            context.abort(grpc.StatusCode.UNAVAILABLE, "Lyrics temporarily unavailable")

    def MusicKeyVersion(self, request, context):
        try:
            return messages.KeyVersion(version=self.vault.refresh_keys())
        except (OSError, ValueError, TypeError, KeyError):
            context.abort(grpc.StatusCode.UNAVAILABLE, "Music key update failed")

    def RekeyYandexToken(self, request, context):
        old = request.credential
        try:
            access, refresh = self.vault.open(request.account_id, old, request.provider or "yandex_music")
        except (InvalidTag, ValueError, TypeError):
            context.abort(grpc.StatusCode.FAILED_PRECONDITION, "Cannot open music token")
        return self.vault.seal(request.account_id, access, refresh, old.expires_at, request.provider or "yandex_music")

    def GoogleLogin(self, request, context):
        try:
            return self.google.handle(request)
        except Exception:
            return messages.LoginStatus(state="unavailable")

    def GoogleCallback(self, request, context):
        try:
            return self.google.callback(request.query)
        except ValueError:
            return messages.LoginStatus(state="denied")

    def Playlists(self, request, context):
        token = self.vault.access(request, request.provider)
        if not token:
            context.abort(grpc.StatusCode.FAILED_PRECONDITION, "Account required")
        try:
            if request.provider == playlists.YOUTUBE:
                return playlists.youtube_page(token, request.playlist, request.page)
            if request.provider == "yandex_music":
                return playlists.yandex_page(token, request.playlist)
        except Exception:
            context.abort(grpc.StatusCode.UNAVAILABLE, "Playlist service unavailable")
        context.abort(grpc.StatusCode.INVALID_ARGUMENT, "Unknown provider")

    def YandexLogin(self, request, context):
        if request.account_id <= 0 or not request.session:
            context.abort(grpc.StatusCode.INVALID_ARGUMENT, "Missing Slopify account")
        with self.logins_lock:
            login = self.logins.get(request.account_id)
            if login is None:
                login = self.logins[request.account_id] = MusicLogin(self.vault)
        return login.handle(request)

    def require_proxy(self, context):
        if self.proxy is None:
            context.abort(grpc.StatusCode.FAILED_PRECONDITION, "YouTube Music proxy is not configured")

    def youtube_music(self, context, deadline, *args):
        self.require_proxy(context)
        config = (shlex.join(("--proxy", self.proxy)) + "\n").encode()
        data = run(context, deadline, *YTDLP, *args, input_data=config, capture=True,
                   retryable="--load-info-json" in args)
        try:
            return json.loads(data)
        except ValueError:
            context.abort(grpc.StatusCode.UNAVAILABLE, "YouTube Music did not return results")

    def Search(self, request, context):
        query = request.query.strip()
        if not 1 <= len(query) <= 150 or not query.isprintable():
            context.abort(grpc.StatusCode.INVALID_ARGUMENT, "Invalid search query")
        payload = {"query": query, "proxy": self.proxy}
        if request.kind:
            if request.kind != "all" and not (
                music_search.BROWSE_ID.fullmatch(query)
                and ((request.kind == "album" and query.startswith(("MPRE", "VLPL")))
                     or (request.kind == "artist" and query.startswith("UC")))
            ):
                context.abort(grpc.StatusCode.INVALID_ARGUMENT, "Invalid YouTube Music collection")
            payload["kind"] = request.kind
        deadline = time.monotonic() + 10
        self.require_proxy(context)
        data = json.loads(run(
            context, deadline, sys.executable, str(Path(__file__).with_name("music_search.py")),
            input_data=json.dumps(payload).encode(), capture=True,
        ))
        results = []
        seen = set()
        for entry in data.get("entries") or []:
            if not entry:
                continue
            video_id = entry.get("id", "")
            duration = entry.get("duration")
            if (
                isinstance(video_id, str)
                and VIDEO_ID.fullmatch(video_id)
                and video_id not in seen
                # Artist previews can omit durations. Download still checks the actual duration.
                and ((request.kind == "artist" and duration is None)
                     or (isinstance(duration, (int, float)) and 0 < duration <= MAX_DURATION))
            ):
                seen.add(video_id)
                results.append(messages.SearchResult(
                    video_id=video_id, title=title(entry), artist=artist(entry), duration_ms=round((duration or 0) * 1000),
                ))
        response = messages.SearchResponse(results=results)
        for item in data.get("collections", []):
            key = item["id"]
            if not music_search.BROWSE_ID.fullmatch(key) or not item["title"]:
                continue
            response.collections.add(browse_id=key, title=label(item["title"], ""), artist=label(item["artist"], ""))
            # Only retain URLs validated by music_release.cover_url, never arbitrary client URLs.
            if item.get("cover"):
                with self.artwork_lock:
                    self.artwork[key] = item["cover"]
                    if len(self.artwork) > 1024:
                        self.artwork.pop(next(iter(self.artwork)))
        return response

    def SearchYandex(self, request, context):
        query = request.query.strip()
        if not 1 <= len(query) <= 150 or not query.isprintable():
            context.abort(grpc.StatusCode.INVALID_ARGUMENT, "Invalid search query")
        if request.kind in ("artist", "album") and not re.fullmatch(r"[0-9]{1,32}", query):
            context.abort(grpc.StatusCode.INVALID_ARGUMENT, "Invalid catalog ID")
        try:
            client = catalog.Client(self.vault.access(request))
            response = messages.YandexResults()
            for kind, item, album in catalog.online_results(client, query, request.kind):
                if not re.fullmatch(r"[0-9]{1,32}", str(item.id)):
                    continue
                if kind == "artist":
                    if item.name:
                        response.tracks.add(kind=kind, id=str(item.id), title=label(item.name, ""),
                                            cover_url=catalog.artist_url(item))
                    continue
                if not item.title or not album.title or not item.artists:
                    continue
                if kind == "track" and not 0 < (item.duration_ms or 0) <= MAX_DURATION * 1000:
                    continue
                response.tracks.add(
                    kind=kind, id=str(item.id), title=catalog.full_title(item)[:150],
                    artist=", ".join(item.artists_name())[:150],
                    duration_ms=item.duration_ms if kind == "track" else 0,
                    album=catalog.full_title(album)[:150], year=album.year or 0,
                    album_id=str(album.id), cover_url=catalog.cover_url(album),
                )
                if request.kind != "album" and len(response.tracks) >= 100:
                    break
            return response
        except Exception:
            context.abort(grpc.StatusCode.UNAVAILABLE, "Yandex Music search failed")

    def ArtistPhoto(self, request, context):
        try:
            image = catalog.artist_photo(request, MAX_PHOTO_BYTES)
        except Exception as error:
            log.warning("service=downloader Yandex Music artist photo unavailable error=%s", type(error).__name__)
            image = None
        if not image and self.proxy and context.is_active():
            payload = dict(video_id=request.video_id, artist=request.artist, title=request.title,
                           proxy=self.proxy, limit=MAX_PHOTO_BYTES)
            with tempfile.TemporaryDirectory() as root, suppress(OSError, subprocess.SubprocessError):
                subprocess.run(
                    [sys.executable, str(Path(__file__).with_name("music_release.py"))],
                    input=json.dumps(payload).encode(), cwd=root, env=media_environment(),
                    stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=12, check=True,
                )
                image = catalog.checked_cover((Path(root) / "release.jpg").read_bytes(), MAX_PHOTO_BYTES)
        return messages.ThumbnailResponse(jpeg=image or b"")

    def Thumbnail(self, request, context):
        if re.fullmatch(r"[0-9]{1,32}", request.yandex_artist):
            try:
                image = catalog.latest_cover(request.yandex_artist, MAX_PHOTO_BYTES)
            except Exception:
                context.abort(grpc.StatusCode.UNAVAILABLE, "Release cover unavailable")
            if not image:
                context.abort(grpc.StatusCode.NOT_FOUND, "No release cover")
            return messages.ThumbnailResponse(jpeg=image)
        if music_search.BROWSE_ID.fullmatch(request.browse_id):
            with self.artwork_lock:
                url = self.artwork.get(request.browse_id)
            limit = MAX_PHOTO_BYTES
        elif VIDEO_ID.fullmatch(request.video_id):
            url = f"https://i.ytimg.com/vi/{request.video_id}/mqdefault.jpg"
            limit = MAX_THUMBNAIL_BYTES
        else:
            context.abort(grpc.StatusCode.INVALID_ARGUMENT, "Invalid YouTube Music ID")
        self.require_proxy(context)
        try:
            with YoutubeDL({"proxy": self.proxy, "socket_timeout": 4, "quiet": True,
                            "extractor_retries": 0, "cachedir": False}, auto_init=False) as ydl:
                if not url:
                    url = music_search.collection_cover(music_search.SongSearch(ydl), request.browse_id)
                if not url:
                    context.abort(grpc.StatusCode.NOT_FOUND, "No artwork available")
                with ydl.urlopen(url) as response:
                    jpeg = response.read(limit + 1)
        except HTTPError as error:
            error.close()
            if error.status == 404:
                context.abort(grpc.StatusCode.NOT_FOUND, "YouTube Music did not return a thumbnail")
            context.abort(grpc.StatusCode.UNAVAILABLE, "YouTube Music thumbnail request failed")
        except (RequestError, ExtractorError, KeyError, IndexError):
            context.abort(grpc.StatusCode.UNAVAILABLE, "YouTube Music thumbnail request failed")
        if len(jpeg) > limit or not jpeg.startswith(b"\xff\xd8\xff"):
            context.abort(grpc.StatusCode.UNAVAILABLE, "Invalid YouTube Music thumbnail")
        return messages.ThumbnailResponse(jpeg=jpeg)

    def Download(self, request, context):
        direct = bool(request.yandex_id)
        if direct:
            if request.video_id or not all(re.fullmatch(r"[0-9]{1,32}", value)
                                           for value in (request.yandex_id, request.album_id)):
                context.abort(grpc.StatusCode.INVALID_ARGUMENT, "Invalid Yandex Music ID")
        elif not VIDEO_ID.fullmatch(request.video_id):
            context.abort(grpc.StatusCode.INVALID_ARGUMENT, "Invalid YouTube Music video ID")
        deadline = time.monotonic() + 140
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            options = (
                "--no-playlist", "--dump-single-json", "--no-progress",
                "--socket-timeout", "10", "--retries", "1", "--extractor-retries", "1",
                "--max-filesize", "64M",
                "--match-filter", f"!is_live & duration > 0 & duration <= {MAX_DURATION}",
                "-f", "bestaudio[protocol=https]/best[protocol=https]",
            )
            info = {} if direct else self.youtube_music(
                context, deadline, *options, "--simulate", "--",
                f"https://music.youtube.com/watch?v={request.video_id}",
            )
            audio = root / "track.mp3"
            metadata = messages.TrackMetadata(
                title=title(info), artist=artist(info), year=year(info),
                album=title(info), number=1, artists=artist_names(info.get("artists")),
            )
            image = None
            try:
                token = self.vault.access(request)
                if direct:
                    match = catalog.direct_track(catalog.Client(token), request.yandex_id, request.album_id)
                    if match and not 0 < (match[0].duration_ms or 0) <= MAX_DURATION * 1000:
                        match = None
                else:
                    match = catalog.match_track(token, info)
                if match:
                    track, album, number = match
                    names = artist_names(track.artists_name())
                    metadata = messages.TrackMetadata(
                        title=label(catalog.full_title(track), metadata.title),
                        **release_credit(names, album.artists_name() if album.artists else [], metadata.artist),
                        album=label(catalog.full_title(album), metadata.title),
                        year=album.year, number=number, yandex_id=str(track.id),
                    )
                    image = catalog.cover_bytes(album, MAX_COVER_BYTES)
            except Exception as error:
                log.warning("service=downloader Yandex Music metadata unavailable error=%s", type(error).__name__)
            if not direct and not metadata.yandex_id and context.is_active():
                try:
                    release, image = music_release(request.video_id, self.proxy, root, deadline)
                    if release:
                        metadata = release
                except (OSError, ValueError, TypeError, KeyError) as error:
                    log.warning("service=downloader YouTube Music metadata unavailable error=%s", type(error).__name__)
            source = None
            if metadata.yandex_id:
                try:
                    # Leave room for the cover and ID3 frames in the final MP3.
                    limit = MAX_AUDIO_BYTES - len(image or b"") - CHUNK_BYTES
                    # YouTube Music matches and previews can also download Yandex audio.
                    with self.yandex_downloads:
                        source = yield from report_transfer(yandex_audio(track, root, context, deadline, limit))
                except Exception as error:
                    log.warning("service=downloader Yandex Music audio unavailable error=%s", type(error).__name__)
            if source:
                metadata.yandex_audio = True
                encoding = ("-c:a", "copy")
            else:
                if direct:
                    context.abort(grpc.StatusCode.NOT_FOUND, "Full track unavailable on Yandex Music")
                # Reuse the resolved formats instead of extracting the video a second time.
                details = root / "video.json"

                def fetch():
                    args = (*options, "--no-simulate", "-o", str(root / "source.%(ext)s"))
                    for candidate in (info, alternate_stream(info)):
                        if candidate is None:
                            continue
                        details.write_text(json.dumps(candidate))
                        try:
                            self.youtube_music(context, deadline, *args, "--retries", "0", "--load-info-json", str(details))
                            return
                        except StreamDownloadFailed:
                            # Never resume a partial file across nodes or formats.
                            for partial in root.glob("source.*"):
                                partial.unlink()
                    self.youtube_music(context, deadline, *args, "--",
                                       f"https://music.youtube.com/watch?v={request.video_id}")

                size = info.get("filesize")
                total = size if isinstance(size, int) and 0 < size <= 64 * 1024 * 1024 else 0
                with self.youtube_music_downloads:
                    yield from report_transfer(youtube_music_transfer(fetch, root, total))
                sources = list(root.glob("source.*"))
                if len(sources) != 1:
                    context.abort(grpc.StatusCode.NOT_FOUND, "YouTube Music did not return audio")
                source = sources[0]
                encoding = MP3
            cover_input = ()
            cover_map = ()
            if image:
                cover = root / "cover.jpg"
                cover.write_bytes(image)
                cover_input = ("-i", str(cover))
                cover_map = ("-map", "1:v:0", "-c:v", "copy", "-disposition:v:0", "attached_pic")
            run(
                context, deadline, *FFMPEG, "-protocol_whitelist", "file,pipe",
                "-i", str(source), *cover_input, "-map", "0:a:0", *cover_map,
                "-map_metadata", "-1", *encoding,
                "-id3v2_version", "3", "-metadata", f"title={metadata.title}",
                "-metadata", f"album={metadata.album}", "-metadata", f"artist={', '.join(metadata.track_artists) or metadata.artist}",
                "-metadata", f"album_artist={metadata.artist}",
                "-metadata", f"date={metadata.year}", "-metadata", f"track={metadata.number}", str(audio),
            )
            audio_size = audio.stat().st_size
            if not 0 < audio_size <= MAX_AUDIO_BYTES:
                context.abort(grpc.StatusCode.RESOURCE_EXHAUSTED, "Audio exceeds the size limit")
            provider = "yandex_music" if metadata.yandex_audio else "youtube_music"
            log.info("service=downloader action=prepare_audio provider=%s%s account_id=%d status=ok bytes=%d",
                     provider, download_fields(request), request.account_id, audio_size)
            yield messages.DownloadPart(metadata=metadata)
            if image:
                for offset in range(0, len(image), CHUNK_BYTES):
                    yield messages.DownloadPart(cover=image[offset:offset + CHUNK_BYTES])
            yield from audio_parts(audio)


if __name__ == "__main__":
    handler = logging.StreamHandler()
    handler.setFormatter(LogFormatter())
    log.addHandler(handler)
    log.setLevel(logging.INFO)
    log.propagate = False
    proxy = proxy_config(os.environ.pop("SLOPIFY_YOUTUBE_PROXY", ""))
    if proxy is None:
        log.warning("service=downloader YouTube Music search and download require a valid SLOPIFY_YOUTUBE_PROXY")
    server = grpc.server(ThreadPoolExecutor(max_workers=8), maximum_concurrent_rpcs=8, interceptors=(AccessLog(),))
    service.add_DownloaderServicer_to_server(Downloader(proxy, Vault.load()), server)
    server.add_insecure_port("0.0.0.0:50051")
    server.start()
    log.info("service=downloader action=listen port=50051")
    server.wait_for_termination()
