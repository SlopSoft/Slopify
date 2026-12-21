"""Resolve a YouTube Music recording against its own album track list."""
import json
import re
import sys
from pathlib import Path

from yt_dlp import YoutubeDL
from yt_dlp.extractor.youtube._search import YoutubeMusicSearchURLIE
from yt_dlp.utils import traverse_obj


def browse_id(run):
    return traverse_obj(run, ("navigationEndpoint", "browseEndpoint", "browseId"), expected_type=str) or ""


def track_number(album, video_id):
    sections = album["secondaryContents"]["sectionListRenderer"]["contents"]
    matches = []
    number = 0
    for section in sections:
        shelf = section.get("musicShelfRenderer")
        if not shelf:
            continue
        if shelf.get("continuations"):
            return None
        for row in shelf["contents"]:
            item = row["musicResponsiveListItemRenderer"]
            number += 1
            # The album may play a different video but link to the original song credits.
            credits = traverse_obj(item, ("menu", "menuRenderer", "items", ..., "menuNavigationItemRenderer"))
            if (item.get("playlistItemData", {}).get("videoId") == video_id
                    or any(browse_id(entry) == "MPTC" + video_id for entry in credits)):
                matches.append(number)
    return matches[0] if len(matches) == 1 else None


def cover_url(header, crop=False):
    images = traverse_obj(
        header, ("thumbnail", "musicThumbnailRenderer", "thumbnail", "thumbnails", ..., "url"), expected_type=str,
    )
    for url in images:
        match = re.fullmatch(
            r"(https://(?:yt3|lh3)\.googleusercontent\.com/[A-Za-z0-9_-]+)=w\d+-h\d+[-a-z0-9]*", url,
        )
        if match:
            return match[1] + ("=w600-h600-c-l90-rj" if crop else "=w600-h600-l90-rj")


def music_api(ie, item_id):
    config = ie._download_ytcfg("web_music", item_id)

    def fetch(endpoint, **query):
        return ie._extract_response(
            item_id=item_id, ep=endpoint, query=query, default_client="web_music", ytcfg=config,
            headers=ie.generate_api_headers(ytcfg=config, default_client="web_music"),
        )

    return fetch


def artist_cover(ie, page, artist=None):
    for field in ("musicImmersiveHeaderRenderer", "musicVisualHeaderRenderer"):
        header = page.get("header", {}).get(field, {})
        if header and (not artist or (ie._get_text(header, "title") or "").casefold() == artist.casefold()):
            return (cover_url({"thumbnail": header.get("foregroundThumbnail")}, crop=True)
                    or cover_url(header, crop=True))


def album_header(album):
    sections = album["tabs"][0]["tabRenderer"]["content"]["sectionListRenderer"]["contents"]
    return sections[0]["musicResponsiveHeaderRenderer"]


def release(ie, video_id, artist=None):
    fetch = music_api(ie, video_id)
    queue = fetch("next", videoId=video_id)
    entries = traverse_obj(queue, (
        "contents", "singleColumnMusicWatchNextResultsRenderer", "tabbedRenderer",
        "watchNextTabbedResultsRenderer", "tabs", ..., "tabRenderer", "content",
        "musicQueueRenderer", "content", "playlistPanelRenderer", "contents", ..., "playlistPanelVideoRenderer",
    ))
    song = next((item for item in entries if item.get("videoId") == video_id), None)
    if not song:
        return None
    runs = song["longBylineText"]["runs"]
    if artist:
        channels = {browse_id(run) for run in runs if run.get("text", "").casefold() == artist.casefold()
                    and re.fullmatch(r"UC[A-Za-z0-9_-]{22}", browse_id(run))}
        if len(channels) != 1:
            return None
        return artist_cover(ie, fetch("browse", browseId=channels.pop()), artist)
    artists = [run["text"] for run in runs if browse_id(run).startswith("UC")]
    albums = {browse_id(run) for run in runs if browse_id(run).startswith("MPRE")}
    if len(albums) != 1 or not artists:
        return None
    album = fetch("browse", browseId=albums.pop())["contents"]["twoColumnBrowseResultsRenderer"]
    number = track_number(album, video_id)
    header = album_header(album)
    year = next((int(run["text"]) for run in header["subtitle"]["runs"] if re.fullmatch(r"[1-9]\d{3}", run["text"])), None)
    title = ie._get_text(song, "title")
    name = ie._get_text(header, "title")
    if not number or not year or not title or not name:
        return None
    album_artists = [run["text"] for field in ("straplineTextOne", "subtitle")
                     for run in header.get(field, {}).get("runs", []) if browse_id(run).startswith("UC")]
    return dict(title=title, artists=artists, album_artists=album_artists, album=name, year=year,
                number=number, cover=cover_url(header))


def lookup(video_id, proxy, directory, limit, artist=None, title=None):
    if artist and not video_id:
        from music_search import songs

        matches = {item["id"] for item in songs(f"{artist} {title}", proxy)
                   if item.get("title", "").casefold() == title.casefold()
                   and (item.get("artist") or "").casefold() == artist.casefold()}
        if len(matches) != 1:
            return
        video_id = matches.pop()
    options = {"proxy": proxy, "socket_timeout": 3, "extractor_retries": 0, "quiet": True, "cachedir": False}
    with YoutubeDL(options, auto_init=False) as ydl:
        result = release(YoutubeMusicSearchURLIE(ydl), video_id, artist)
        if not result:
            return
        if artist:
            url = result
        else:
            url = result.pop("cover")
            (directory / "release.json").write_text(json.dumps(result))
        if url:
            with ydl.urlopen(url) as response:
                data = response.read(limit + 1)
            if len(data) <= limit:
                (directory / "release.jpg").write_bytes(data)


if __name__ == "__main__":
    lookup(directory=Path.cwd(), **json.load(sys.stdin))
