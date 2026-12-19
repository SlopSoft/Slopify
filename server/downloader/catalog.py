import re
import subprocess
import time
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, build_opener

from yandex_music import Client

TIMEOUT = 4


def normalize(value):
    return " ".join(value.casefold().split())


def full_title(item):
    return f"{item.title} ({item.version})" if item.version else item.title


def cover_url(album):
    return image_url(album.cover_uri or "")


def image_url(uri):
    if re.fullmatch(r"(?:avatars|music-avatars\.music)\.yandex\.net/get-music-content/[a-zA-Z0-9._/-]+/%%", uri):
        return "https://" + uri.replace("%%", "600x600")
    return ""


def artist_url(artist):
    cover = getattr(artist, "cover", None)
    if not cover or cover.type != "from-artist-photos":
        return ""
    return image_url(cover.uri or "")


def latest_cover(artist_id, limit):
    releases = Client().artists_direct_albums(artist_id, sort_by="year", timeout=TIMEOUT)
    if not releases:
        return None
    albums = sorted(releases.albums, key=lambda a: (a.year or 0, a.release_date or ""), reverse=True)
    for album in albums:
        if cover_url(album):
            return cover_bytes(album, limit)


def artist_photo(request, limit):
    client = Client()
    if request.yandex_track:
        tracks = [t for t in client.tracks([request.yandex_track], timeout=TIMEOUT)
                  if str(t.id) == request.yandex_track]
    else:
        matches = search_tracks(client, f"{request.artist} {request.title}")
        tracks = [t for t in matches if normalize(full_title(t)) == normalize(request.title)
                  and any(normalize(full_title(a)) == normalize(request.album) for a in t.albums)]
    ids = {str(person.id) for track in tracks for person in track.artists or []
           if normalize(person.name or "") == normalize(request.artist) and person.id}
    if len(ids) != 1:
        return None
    artist_id = ids.pop()
    artists = client.artists([artist_id], timeout=TIMEOUT)
    for artist in artists:
        if str(artist.id) == artist_id and normalize(artist.name) == normalize(request.artist):
            return fetch_image(artist_url(artist), limit)


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def audio_url(url):
    parsed = urlsplit(url)
    return parsed.scheme == "https" and re.fullmatch(
        r"(?:[a-zA-Z0-9-]+\.)+(?:yandex\.net|yandex\.ru)", parsed.netloc,
    )


class AudioRedirect(HTTPRedirectHandler):
    max_redirections = 3

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if not audio_url(newurl):
            return None
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def audio_variants(track):
    variants = [
        item for item in track.get_download_info(timeout=TIMEOUT)
        if item.preview is False and item.codec in ("mp3", "aac", "flac")
        and audio_url(item.download_info_url)
    ]
    return sorted(variants, key=lambda item: (item.codec == "flac", item.bitrate_in_kbps, item.codec == "mp3"),
                  reverse=True)


def download_audio(variant, path, limit, deadline, active):
    url = variant.get_direct_link(timeout=TIMEOUT, allow_redirects=False)
    if not audio_url(url):
        return False
    with build_opener(AudioRedirect).open(url, timeout=TIMEOUT) as response:
        if response.status != 200 or (response.length or 0) > limit:
            return False
        total = response.length or 0
        with path.open("wb") as target:
            yield 0, total
            reported = 0
            while active() and time.monotonic() < deadline:
                chunk = response.read1(65536)
                if not chunk:
                    if response.length in (0, None) and target.tell():
                        yield target.tell(), total
                        return True
                    break
                if target.tell() + len(chunk) > limit:
                    break
                target.write(chunk)
                if target.tell() - reported >= 128 * 1024:
                    reported = target.tell()
                    yield reported, total
    return False


def cover_bytes(album, limit):
    return fetch_image(cover_url(album), limit)


def fetch_image(url, limit):
    if not url:
        return None
    with build_opener(NoRedirect).open(url, timeout=TIMEOUT) as response:
        return checked_cover(response.read(limit + 1), limit)


def checked_cover(data, limit):
    if len(data) > limit or not data.startswith(b"\xff\xd8\xff"):
        return None
    dimensions = subprocess.run(
        ["ffprobe", "-v", "error", "-protocol_whitelist", "pipe", "-f", "mjpeg",
         "-show_entries", "stream=width,height", "-of", "csv=p=0", "pipe:0"],
        input=data, capture_output=True, timeout=TIMEOUT,
    )
    if dimensions.returncode or dimensions.stdout.strip() != b"600,600":
        return None
    return data


def search_tracks(client, query):
    result = client.search(query, type_="track", nocorrect=True, timeout=TIMEOUT)
    if not result or not result.tracks:
        return []
    return [t for t in result.tracks.results or [] if t.title and t.artists and t.albums
            and t.duration_ms and str(t.id).isascii() and str(t.id).isdigit()]


def recording(info):
    artists = info.get("artists")
    artist = ", ".join(artists) if artists else info.get("artist")
    name = info.get("track") or info.get("title")
    uploader = info.get("uploader") or ""
    channel = info.get("channel") or uploader
    if not artist and uploader.endswith(" - Topic"):
        artist = uploader.removesuffix(" - Topic")
    if info.get("track") or not name:
        return artist, name

    # Only trust an artist prefix confirmed by the channel or structured metadata.
    match = re.fullmatch(
        r"(.+?)\s+[-–—]\s+(.+?)\s+\(official audio\)(?:\s*\|\s*([^|]+))?",
        name, re.IGNORECASE,
    )
    if match and normalize(match[1]) == normalize(artist or channel):
        if match[3] and re.search(r"\b(remix|mix|live|edit|version|slowed|sped|acoustic|cover)\b", match[3], re.IGNORECASE):
            return None, None
        return artist or channel, match[2]
    return artist, name


def match_track(token, info):
    artist, name = recording(info)
    duration = info.get("duration")
    if not name or not artist or not duration:
        return None
    client = Client(token)
    candidates = {}
    for track in search_tracks(client, f"{artist} {name}"):
        if (normalize(", ".join(track.artists_name())) != normalize(artist)
                or normalize(full_title(track)) != normalize(name)
                or abs(track.duration_ms - duration * 1000) > 2000):
            continue
        for album in track.albums:
            if info.get("album") and normalize(full_title(album)) != normalize(info["album"]):
                continue
            candidates[track.id, album.id] = (track, album)
    if len(candidates) != 1:
        return None
    track, album = next(iter(candidates.values()))
    return release_track(client, track, album)


def release_track(client, track, album):
    if not album.title or not album.year:
        return None
    position = album.track_position
    first_disc = position and position.volume == 1
    if not first_disc or not album.artists:
        release = client.albums_with_tracks(album.id, timeout=TIMEOUT)
        if not release or release.id != album.id:
            return None
        if not album.artists and release.artists:
            album = release
    if first_disc:
        number = position.index
    else:
        ids = [str(t.id) for volume in release.volumes for t in volume]
        if ids.count(str(track.id)) != 1:
            return None
        number = ids.index(str(track.id)) + 1
    if not 1 <= number <= 32767 or not 1 <= album.year <= 9999:
        return None
    return track, album, number


def direct_track(client, track_id, album_id):
    tracks = client.tracks([f"{track_id}:{album_id}"], timeout=TIMEOUT)
    for track in tracks:
        if str(track.id) != track_id or not track.title or not track.artists:
            continue
        for album in track.albums:
            if str(album.id) == album_id:
                return release_track(client, track, album)
    return None


def online_results(client, query, kind):
    if kind == "album":
        album = client.albums_with_tracks(query, timeout=TIMEOUT)
        if album and str(album.id) == query:
            for volume in album.volumes or []:
                for track in volume:
                    yield "track", track, album
        return
    if kind == "artist":
        page = client.artists_tracks(query, page_size=50, timeout=TIMEOUT)
        tracks = page.tracks if page else []
    elif kind == "all":
        result = client.search(query, type_="all", nocorrect=True, timeout=TIMEOUT)
        if not result:
            return
        if result.artists:
            for artist in (result.artists.results or [])[:10]:
                yield "artist", artist, None
        if result.albums:
            for album in (result.albums.results or [])[:10]:
                yield "album", album, album
        tracks = result.tracks.results if result.tracks else []
    else:
        tracks = search_tracks(client, query)
    for track in (tracks or [])[:50 if kind == "artist" else 15]:
        if track.albums:
            yield "track", track, track.albums[0]
