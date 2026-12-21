import json
import re
import sys
from concurrent.futures import ThreadPoolExecutor
from itertools import islice
from urllib.parse import quote_plus

from yt_dlp import YoutubeDL
from yt_dlp.extractor.youtube._search import YoutubeMusicSearchURLIE
from yt_dlp.utils import ExtractorError, parse_duration, traverse_obj

from music_release import album_header, artist_cover, browse_id, cover_url, music_api


class SongSearch(YoutubeMusicSearchURLIE):
    # The pinned yt-dlp extractor normally drops artist and duration in flat results.
    def _music_reponsive_list_entry(self, renderer):
        entry = super()._music_reponsive_list_entry(renderer)
        if not entry or not entry.get("title"):
            return None
        columns = [
            self._get_text(column, ("musicResponsiveListItemFlexColumnRenderer", "text"))
            for column in renderer.get("flexColumns", [])
        ]
        if len(columns) < 2 or not columns[1]:
            return None
        duration = self._get_text(renderer, ("fixedColumns", 0, "musicResponsiveListItemFixedColumnRenderer", "text"))
        details = columns[1].split(" • ")
        entry.update(artist=details[0], duration=parse_duration(duration or (details[-1] if len(details) > 1 else columns[-1])))
        return entry


def music_client(proxy):
    return YoutubeDL({
        "proxy": proxy, "socket_timeout": 4, "extractor_retries": 0,
        "quiet": True, "cachedir": False,
    }, auto_init=False)


def songs(query, proxy):
    with music_client(proxy) as ydl:
        result = SongSearch(ydl).extract(f"https://music.youtube.com/search?q={quote_plus(query)}#songs")
        return list(islice(result["entries"], 15))


BROWSE_ID = re.compile(r"UC[A-Za-z0-9_-]{22}|MPRE[A-Za-z0-9_-]{1,60}|VLPL[A-Za-z0-9_-]{32}")


def columns(item):
    return [c.get("musicResponsiveListItemFlexColumnRenderer", {}).get("text", {}).get("runs", [])
            for c in item.get("flexColumns", [])]


def credit(runs):
    return ", ".join(run["text"] for run in runs if browse_id(run).startswith("UC"))


def search_rows(ie, fetch, query, section):
    response = fetch("search", query=query, params=ie._SECTIONS[section])
    return traverse_obj(response, (
        "contents", "tabbedSearchResultsRenderer", "tabs", ..., "tabRenderer", "content",
        "sectionListRenderer", "contents", ..., "musicShelfRenderer", "contents", ...,
        "musicResponsiveListItemRenderer",
    ))


def artist_playlist(query, proxy):
    # A regional catalog can omit a release but still list its title video.
    with music_client(proxy) as ydl:
        ydl.params["socket_timeout"] = 2.5
        ie = SongSearch(ydl)
        fetch = music_api(ie, query)
        for row in search_rows(ie, fetch, query, "videos")[:5]:
            fields = columns(row)
            if len(fields) < 2 or not fields[0] or not fields[1]:
                continue
            title = fields[0][0]["text"].strip()
            artist = fields[1][0]["text"].strip()
            channel = browse_id(fields[1][0])
            if not channel.startswith("UC") or not BROWSE_ID.fullmatch(channel) or not artist or not title:
                continue
            if query.casefold() not in (title.casefold(), f"{artist} {title}".casefold(), f"{title} {artist}".casefold()):
                continue
            page = fetch("browse", browseId=channel)
            playlists = traverse_obj(page, (
                "contents", "singleColumnBrowseResultsRenderer", "tabs", ..., "tabRenderer", "content",
                "sectionListRenderer", "contents", ..., "musicCarouselShelfRenderer", "contents", ...,
                "musicTwoRowItemRenderer",
            ))
            for item in playlists:
                key = browse_id(item)
                if not key.startswith("VLPL") or not BROWSE_ID.fullmatch(key):
                    continue
                owner = credit(item.get("subtitle", {}).get("runs", []))
                name = ie._get_text(item, "title") or ""
                if owner.casefold() != artist.casefold():
                    continue
                pattern = rf"{re.escape(artist)}\s+[-–—]\s+{re.escape(title)}(?:\s+\(\d{{4}}\))?"
                if re.fullmatch(pattern, name, re.IGNORECASE):
                    return dict(id=key, title=title, artist=artist)
            break  # Only inspect one channel per query.


def collections(query, proxy, section):
    with music_client(proxy) as ydl:
        ie = SongSearch(ydl)
        rows = search_rows(ie, music_api(ie, query), query, section)
        results = []
        for row in rows:
            key = browse_id(row)
            fields = columns(row)
            if key.startswith("VLPL") or not BROWSE_ID.fullmatch(key) or not fields or not fields[0]:
                continue
            name = fields[0][0]["text"]
            artist = credit(fields[1]) if key.startswith("MPRE") and len(fields) > 1 else ""
            results.append(dict(id=key, title=name, artist=artist, cover=cover_url(row, crop=key.startswith("UC"))))
            if len(results) == 10:
                break
        return results


def collection_cover(ie, key):
    page = music_api(ie, key)("browse", browseId=key)
    if key.startswith("UC"):
        return artist_cover(ie, page)
    album = page["contents"]["twoColumnBrowseResultsRenderer"]
    if key.startswith("VLPL"):
        video = traverse_obj(album, ("secondaryContents", "sectionListRenderer", "contents", ...,
                                     "musicPlaylistShelfRenderer", "contents", 0, "musicResponsiveListItemRenderer",
                                     "playlistItemData", "videoId"), get_all=False)
        if re.fullmatch(r"[A-Za-z0-9_-]{11}", video or ""):
            return f"https://i.ytimg.com/vi/{video}/mqdefault.jpg"
        return None
    return cover_url(album_header(album))


def artist_songs(fetch, page):
    sections = page["contents"]["singleColumnBrowseResultsRenderer"]["tabs"][0]["tabRenderer"]["content"]
    shelf = next((s["musicShelfRenderer"] for s in sections["sectionListRenderer"]["contents"]
                  if "musicShelfRenderer" in s), {})
    endpoint = shelf.get("bottomEndpoint", {}).get("browseEndpoint", {})
    if endpoint.get("browseId", "").startswith("VL"):
        try:
            playlist = fetch("browse", browseId=endpoint["browseId"], params=endpoint.get("params", ""))
            rows = traverse_obj(playlist, (
                "contents", "singleColumnBrowseResultsRenderer", "tabs", ..., "tabRenderer", "content",
                "sectionListRenderer", "contents", ..., "musicPlaylistShelfRenderer", "contents", ...,
            ))
            if rows:
                return rows[:50]
        except ExtractorError:
            pass
    return shelf.get("contents", [])[:50]


def tracks(ie, key):
    fetch = music_api(ie, key)
    page = fetch("browse", browseId=key)
    if key.startswith("UC"):
        rows = artist_songs(fetch, page)
        fallback = ""
    else:
        album = page["contents"]["twoColumnBrowseResultsRenderer"]
        header = album_header(album)
        fallback = credit(header.get("straplineTextOne", {}).get("runs", []))
        shelf = "musicPlaylistShelfRenderer" if key.startswith("VLPL") else "musicShelfRenderer"
        rows = traverse_obj(album, ("secondaryContents", "sectionListRenderer", "contents", ...,
                                    shelf, "contents", ...))
    entries = []
    for row in rows:
        item = row.get("musicResponsiveListItemRenderer", {})
        video = item.get("playlistItemData", {}).get("videoId")
        fields = columns(item)
        if not video or not fields or not fields[0]:
            continue
        if item.get("musicItemRendererDisplayPolicy") == "MUSIC_ITEM_RENDERER_DISPLAY_POLICY_GREY_OUT":
            continue
        # The playable album video can differ from the recording linked by song credits.
        credits = traverse_obj(item, ("menu", "menuRenderer", "items", ..., "menuNavigationItemRenderer"))
        video = next((browse_id(c)[4:] for c in credits if re.fullmatch(r"MPTC[A-Za-z0-9_-]{11}", browse_id(c))), video)
        duration = ie._get_text(item, ("fixedColumns", 0, "musicResponsiveListItemFixedColumnRenderer", "text"))
        artist = credit(fields[1]) if len(fields) > 1 else ""
        entries.append(dict(id=video, title=fields[0][0]["text"], artist=artist or fallback,
                            duration=parse_duration(duration)))
    return entries


def search(query, proxy, kind=""):
    if kind in ("artist", "album"):
        with music_client(proxy) as ydl:
            return {"entries": tracks(SongSearch(ydl), query)}
    if kind != "all":
        return {"entries": songs(query, proxy)}
    result = {"entries": [], "collections": []}
    with ThreadPoolExecutor(max_workers=4) as pool:
        jobs = [pool.submit(songs, query, proxy),
                pool.submit(collections, query, proxy, "albums"),
                pool.submit(collections, query, proxy, "artists")]
        fallback = pool.submit(artist_playlist, query, proxy)
        failed = 0
        for index, job in enumerate(jobs):
            try:
                result["entries" if index == 0 else "collections"].extend(job.result())
            except (ExtractorError, KeyError, IndexError):
                failed += 1
                if failed == len(jobs):
                    raise
        try:
            playlist = fallback.result()
        except (ExtractorError, KeyError, IndexError):
            playlist = None
        albums = [item for item in result["collections"] if item["id"].startswith("MPRE")]
        if playlist and not any(
            item["title"].casefold() == playlist["title"].casefold()
            and item["artist"].casefold() == playlist["artist"].casefold() for item in albums
        ):
            if len(albums) == 10:
                result["collections"].remove(albums[-1])
            result["collections"].insert(0, playlist)
    return result


if __name__ == "__main__":
    print(json.dumps(search(**json.load(sys.stdin))))
