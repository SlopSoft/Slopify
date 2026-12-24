import json
import os
from pathlib import Path
from threading import Lock
from time import time
from urllib.error import HTTPError
from urllib.parse import urlencode, urlsplit
from urllib.request import build_opener

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from downloader_pb2 import Credential

import music_keys
from catalog import NoRedirect


def google_redirect(uri):
    if not isinstance(uri, str) or any(c.isspace() for c in uri):
        return False
    try:
        target = urlsplit(uri)
        return (target.scheme == "https" and bool(target.hostname) and target.username is None
                and not target.query and not target.fragment and target.path.endswith("/oauth/google"))
    except ValueError:
        return False


def google_credentials(directory):
    path = directory / "google_oauth.json"
    if not path.exists():
        exports = list(directory.glob("client_secret_*.apps.googleusercontent.com.json"))
        if not exports:
            return None
        if len(exports) != 1:
            raise ValueError("Multiple Google clients: select one as google_oauth.json")
        path = exports[0]
    data = json.loads(path.read_bytes())
    installed = data.get("installed") if isinstance(data, dict) else None
    if isinstance(installed, dict) and installed.get("redirect_uris") == ["http://localhost"]:
        return {
            "client_id": installed.get("client_id"),
            "client_secret": installed.get("client_secret"),
            "desktop": True,
        }
    web = data.get("web") if isinstance(data, dict) else None
    if not isinstance(web, dict) or not isinstance(web.get("redirect_uris"), list):
        raise ValueError("Expected a Google Desktop or Web application export with redirect_uris")
    redirects = {uri for uri in web["redirect_uris"] if google_redirect(uri)}
    if len(redirects) != 1:
        raise ValueError("Expected one HTTPS redirect URI ending in /oauth/google")
    return {
        "client_id": web.get("client_id"),
        "client_secret": web.get("client_secret"),
        "redirect_uri": redirects.pop(),
    }


class Vault:
    def __init__(self, config):
        keys = {int(v): bytes.fromhex(key) for v, key in config["keys"].items()}
        if not keys or any(len(key) != 32 or not 0 < v < 2**31 for v, key in keys.items()):
            raise ValueError("Invalid music key configuration")
        self.material = config["keys"].copy()
        self.keys = {v: AESGCM(key) for v, key in keys.items()}
        self.current = max(keys)
        self.lock = Lock()
        self.google = config.get("google")
        if self.google is not None:
            if not isinstance(self.google, dict) or not all(
                isinstance(self.google.get(key), str) and self.google[key]
                for key in ("client_id", "client_secret")
            ):
                raise ValueError("Incomplete Google OAuth configuration")
            if self.google.get("desktop") is not True and not google_redirect(self.google.get("redirect_uri")):
                raise ValueError("Invalid Google OAuth redirect URI")
        self.oauth = config.get("oauth")
        if self.oauth is not None and (
            set(self.oauth) != {"client_id", "client_secret"}
            or not all(isinstance(value, str) and value for value in self.oauth.values())
        ):
            raise ValueError("Incomplete OAuth configuration")

    @classmethod
    def load(cls):
        path = Path(os.environ.get("SLOPIFY_MUSIC_KEYS_FILE", "/run/music-keys/music_keys.json"))
        config = json.loads(path.read_bytes())
        google = google_credentials(path.parent)
        if google is not None:
            config["google"] = google
        vault = cls(config)
        vault.path = path
        days = int(os.environ.get("SLOPIFY_TOKEN_ROTATION_DAYS", "90"))
        if days < 1:
            raise ValueError("SLOPIFY_TOKEN_ROTATION_DAYS must be positive")
        vault.interval = days * 86400
        return vault

    def refresh_keys(self):
        with self.lock:
            data = music_keys.update(self.path, os.getuid(), interval=self.interval, expected=self.material)
            if data["keys"] != self.material:
                updated = Vault({**data, "google": self.google})
                self.keys = updated.keys
                self.material = updated.material
                self.current = updated.current
            return self.current

    @staticmethod
    def aad(account, version, expires, provider="yandex_music"):
        if account <= 0:
            raise ValueError("Invalid account")
        return f"slopify:1:{provider}:{account}:{version}:{expires}".encode()

    def seal(self, account, access, refresh, expires, provider="yandex_music"):
        nonce = os.urandom(12)
        payload = json.dumps([access, refresh], separators=(",", ":")).encode()
        version = self.current
        aad = self.aad(account, version, expires, provider)
        return Credential(
            encrypted_token=self.keys[version].encrypt(nonce, payload, aad),
            nonce=nonce, key_version=version, expires_at=expires,
        )

    def open(self, account, credential, provider="yandex_music"):
        aad = self.aad(account, credential.key_version, credential.expires_at, provider)
        if credential.key_version not in self.keys:
            raise InvalidTag
        return json.loads(self.keys[credential.key_version].decrypt(
            credential.nonce, credential.encrypted_token, aad,
        ))

    def access(self, request, provider="yandex_music"):
        if not request.HasField("credential"):
            return None
        credential = request.credential
        access, _ = self.open(request.account_id, credential, provider)
        if credential.expires_at and time() >= credential.expires_at:
            return None
        return access

    def renew(self, account, credential, provider="yandex_music"):
        access, refresh = self.open(account, credential, provider)
        expires = credential.expires_at
        if expires and time() >= expires:
            google = provider == "youtube_music"
            config = self.google if google else self.oauth
            if not refresh or not config:
                return None
            body = urlencode({
                "grant_type": "refresh_token", "refresh_token": refresh,
                "client_id": config["client_id"], "client_secret": config["client_secret"],
            }).encode()
            try:
                url = "https://oauth2.googleapis.com/token" if google else "https://oauth.yandex.ru/token"
                with build_opener(NoRedirect).open(url, body, timeout=5) as response:
                    result = json.load(response)
            except HTTPError as error:
                if error.code == 400 and json.load(error).get("error") == "invalid_grant":
                    return None
                raise
            access = result["access_token"]
            refresh = result.get("refresh_token") or refresh
            lifetime = int(result["expires_in"])
            if not access or lifetime <= 0:
                raise ValueError("Invalid OAuth response")
            expires = int(time()) + lifetime
        elif credential.key_version == self.current:
            return credential
        return self.seal(account, access, refresh, expires, provider)
