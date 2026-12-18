import json
import re
import time
from http.client import HTTPSConnection
from threading import Lock
from urllib.parse import urlencode

import downloader_pb2 as messages

USER_AGENT = "Slopify v0.1.0 (https://github.com/SlopSoft/Slopify)"
TIMESTAMP = re.compile(r"\[\d{1,3}:[0-5]\d(?:\.\d{1,3})?\]")
_lock = Lock()
_next_request = 0.0


def fetch(artist, title, album):
    global _next_request
    query = urlencode({"artist_name": artist, "track_name": title, "album_name": album})
    with _lock:
        delay = _next_request - time.monotonic()
        if delay > 1:
            raise OSError("LRCLIB temporarily unavailable")
        if delay > 0:
            time.sleep(delay)
        _next_request = time.monotonic() + 0.8
    client = HTTPSConnection("lrclib.net", timeout=4)
    try:
        client.request("GET", "/api/get?" + query, headers={"User-Agent": USER_AGENT})
        response = client.getresponse()
        if response.status == 404:
            return None
        if response.status in (429, 503):
            wait = int(response.getheader("Retry-After") or 10)
            with _lock:
                _next_request = max(_next_request, time.monotonic() + max(1, wait))
        if response.status != 200:
            raise OSError("LRCLIB request failed")
        return json.loads(response.read(512 * 1024))
    finally:
        client.close()


def normalized(value):
    return re.sub(r"[^\w]", "", value.casefold().replace("ё", "е"))


def lookup(request):
    artist, title, album = request.artist, request.title, request.album
    prefix = artist + " - "
    if title.casefold().startswith(prefix.casefold()):
        title = title[len(prefix):]
    record = fetch(artist, title, album)
    if record is None or record.get("instrumental"):
        return messages.LyricsResponse()
    for key, expected in (("artistName", artist), ("trackName", title), ("albumName", album)):
        if normalized(record[key]) != normalized(expected):
            return messages.LyricsResponse()
    synced = record.get("syncedLyrics") or ""
    timed = bool(TIMESTAMP.search(synced))
    text = (synced if timed else record.get("plainLyrics") or "").strip()
    if len(text.encode()) > 96 * 1024 or "\x00" in text:
        raise ValueError("Invalid lyrics")
    return messages.LyricsResponse(text=text, synced=timed, duration=round(record["duration"]))
