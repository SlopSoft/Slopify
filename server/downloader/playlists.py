import base64
import hashlib
import json
import re
import secrets
from threading import Lock
from time import monotonic, time
from urllib.parse import parse_qs, urlencode
from urllib.request import Request, build_opener

from cryptography.exceptions import InvalidTag
from downloader_pb2 import LoginStatus, PlaylistPage

import catalog

YOUTUBE = "youtube_music"
SCOPE = "https://www.googleapis.com/auth/youtube.readonly"


class GoogleLogin:
    def __init__(self, vault):
        self.vault = vault
        self.pending = {}
        self.lock = Lock()

    def callback(self, query):
        fields = parse_qs(query, max_num_fields=20)
        state = fields.get("state", [""])[0]
        code = fields.get("code", [""])[0]
        with self.lock:
            entry = self.pending.get(state)
            if not entry or entry["desktop"] or not code or "code" in entry or entry["deadline"] <= monotonic():
                return LoginStatus(state="denied")
            entry["code"] = code
            entry["pin"] = f"{secrets.randbelow(10**8):08d}"
            return LoginStatus(state="pending", user_code=entry["pin"])

    def handle(self, request):
        config = self.vault.google
        if not config and request.action != "disconnect":
            return LoginStatus(state="disabled")
        account, action = request.account_id, request.action
        desktop = bool(config and config.get("desktop") is True)
        idle = "desktop" if desktop else "idle"
        if action != "disconnect" and request.HasField("credential"):
            try:
                saved = self.vault.renew(account, request.credential, YOUTUBE)
            except InvalidTag:
                return LoginStatus(state="locked")
            return LoginStatus(state="connected", credential=saved) if saved else LoginStatus(state="expired")

        with self.lock:
            self.pending = {k: v for k, v in self.pending.items() if v["deadline"] > monotonic()}
            state = next((k for k, v in self.pending.items() if v["account"] == account), None)
            entry = self.pending.get(state)
            if action == "disconnect":
                self.pending.pop(state, None)
                return LoginStatus(state=idle)
            if entry and entry["session"] != request.session:
                return LoginStatus(state="busy")
            if action == "cancel":
                self.pending.pop(state, None)
                return LoginStatus(state=idle)
            redirect = None
            if desktop and action.startswith("desktop:"):
                port = action.removeprefix("desktop:")
                if not re.fullmatch(r"[0-9]{4,5}", port) or not 1024 <= int(port) <= 65535:
                    return LoginStatus(state="denied")
                # A new listener replaces an abandoned login in this session.
                self.pending.pop(state, None)
                redirect = f"http://127.0.0.1:{port}"
            elif desktop and not action.startswith("complete:"):
                return LoginStatus(state=idle)
            elif not desktop and not entry and action == "start":
                redirect = config["redirect_uri"]
            if redirect:
                state = secrets.token_urlsafe(32)
                verifier = secrets.token_urlsafe(48)
                challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).decode().rstrip("=")
                params = urlencode({
                    "client_id": config["client_id"], "redirect_uri": redirect,
                    "response_type": "code", "scope": SCOPE, "access_type": "offline",
                    "prompt": "consent", "state": state, "code_challenge": challenge,
                    "code_challenge_method": "S256",
                })
                entry = self.pending[state] = {
                    "account": account, "session": request.session, "deadline": monotonic() + 600,
                    "desktop": desktop, "redirect": redirect,
                    "verifier": verifier, "url": "https://accounts.google.com/o/oauth2/v2/auth?" + params,
                }
            if not entry:
                return LoginStatus(state="denied" if desktop else "idle")
            if desktop and action.startswith("complete:"):
                returned, _, code = action.removeprefix("complete:").partition(":")
                if not code or not secrets.compare_digest(state, returned):
                    return LoginStatus(state="denied")
                entry["code"] = code
            elif action.startswith("confirm:"):
                if not entry.get("pin") or not secrets.compare_digest(entry["pin"], action[8:]):
                    del self.pending[state]
                    return LoginStatus(state="denied")
            else:
                return LoginStatus(state="pending", user_code=entry["url"])
            del self.pending[state]

        body = urlencode({
            "client_id": config["client_id"], "client_secret": config["client_secret"],
            "redirect_uri": entry["redirect"], "code": entry["code"],
            "grant_type": "authorization_code", "code_verifier": entry["verifier"],
        }).encode()
        with build_opener(catalog.NoRedirect).open("https://oauth2.googleapis.com/token", body, timeout=5) as response:
            data = json.load(response)
        if not data.get("refresh_token") or not data.get("access_token") or SCOPE not in data.get("scope", "").split():
            return LoginStatus(state="denied")
        saved = self.vault.seal(account, data["access_token"], data["refresh_token"],
                                int(time()) + int(data["expires_in"]), YOUTUBE)
        return LoginStatus(state="connected", credential=saved)


def youtube_page(token, playlist, page):
    params = {"maxResults": 50}
    if page:
        params["pageToken"] = page
    if playlist:
        resource = "playlistItems"
        params.update(playlistId=playlist, part="contentDetails")
    else:
        resource = "playlists"
        params.update(mine="true", part="snippet,contentDetails")
    request = Request(f"https://www.googleapis.com/youtube/v3/{resource}?{urlencode(params)}",
                      headers={"Authorization": f"Bearer {token}"})
    with build_opener(catalog.NoRedirect).open(request, timeout=6) as response:
        data = json.load(response)
    result = PlaylistPage(next=data.get("nextPageToken", ""))
    for item in data["items"]:
        details = item.get("contentDetails", {})
        if not playlist:
            result.playlists.add(id=item["id"], name=item["snippet"]["title"][:100], count=details["itemCount"])
        elif re.fullmatch(r"[a-zA-Z0-9_-]{11}", details.get("videoId", "")):
            result.tracks.append("youtube_music/" + details["videoId"])
        else:
            result.unavailable += 1
    return result


def yandex_page(token, playlist):
    client = catalog.Client(token)
    uid = client.account_status(timeout=4).account.uid
    if not uid:
        raise ValueError("Missing account")
    result = PlaylistPage()
    if not playlist:
        # Fetch the potentially large likes collection only when it is selected.
        result.playlists.add(id="likes", name="Мне нравится")
        for item in client.users_playlists_list(user_id=uid, timeout=5):
            result.playlists.add(id=str(item.kind), name=item.title[:100], count=item.track_count or 0)
        return result
    if playlist == "likes":
        likes = client.users_likes_tracks(user_id=uid, timeout=5)
        entries = likes.tracks if likes is not None else []
    elif re.fullmatch(r"[0-9]{1,32}", playlist):
        item = client.users_playlists(playlist, user_id=uid, timeout=5)
        entries = item.tracks or []
        result.unavailable = max(0, (item.track_count or 0) - len(entries))
    else:
        raise ValueError("Invalid playlist")
    for entry in entries:
        track = entry.track
        album = entry.album_id or (track.albums[0].id if track and track.albums else None)
        key = f"{entry.id}-{album}"
        if re.fullmatch(r"[0-9]{1,32}-[0-9]{1,32}", key):
            result.tracks.append("yandex/" + key)
        else:
            result.unavailable += 1
    return result
