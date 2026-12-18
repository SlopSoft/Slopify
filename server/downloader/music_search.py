import json
import sys
from itertools import islice
from urllib.parse import quote_plus

from yt_dlp import YoutubeDL
from yt_dlp.extractor.youtube._search import YoutubeMusicSearchURLIE
from yt_dlp.utils import parse_duration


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


def songs(query, proxy):
    options = {
        "proxy": proxy, "socket_timeout": 4, "extractor_retries": 0,
        "quiet": True, "cachedir": False,
    }
    with YoutubeDL(options, auto_init=False) as ydl:
        result = SongSearch(ydl).extract(f"https://music.youtube.com/search?q={quote_plus(query)}#songs")
        return list(islice(result["entries"], 15))


if __name__ == "__main__":
    print(json.dumps({"entries": songs(**json.load(sys.stdin))}))
