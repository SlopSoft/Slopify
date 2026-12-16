import json
import os
from pathlib import Path
from time import time
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import build_opener

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from downloader_pb2 import Credential

from catalog import NoRedirect


class Vault:
    def __init__(self, config):
        keys = {int(v): bytes.fromhex(key) for v, key in config["keys"].items()}
        if not keys or any(len(key) != 32 or not 0 < v < 2**31 for v, key in keys.items()):
            raise ValueError("Invalid music key configuration")
        self.keys = {v: AESGCM(key) for v, key in keys.items()}
        self.current = max(keys)
        self.oauth = config.get("oauth")
        if self.oauth is not None and (
            set(self.oauth) != {"client_id", "client_secret"}
            or not all(isinstance(value, str) and value for value in self.oauth.values())
        ):
            raise ValueError("Incomplete OAuth configuration")

    @classmethod
    def load(cls):
        path = Path(os.environ.get("SLOPIFY_MUSIC_KEYS_FILE", "/run/secrets/music_keys"))
        return cls(json.loads(path.read_bytes()))

    @staticmethod
    def aad(account, version, expires):
        if account <= 0:
            raise ValueError("Invalid account")
        return f"slopify:1:yandex_music:{account}:{version}:{expires}".encode()

    def seal(self, account, access, refresh, expires):
        nonce = os.urandom(12)
        payload = json.dumps([access, refresh], separators=(",", ":")).encode()
        aad = self.aad(account, self.current, expires)
        return Credential(
            encrypted_token=self.keys[self.current].encrypt(nonce, payload, aad),
            nonce=nonce, key_version=self.current, expires_at=expires,
        )

    def open(self, account, credential):
        aad = self.aad(account, credential.key_version, credential.expires_at)
        if credential.key_version not in self.keys:
            raise InvalidTag
        return json.loads(self.keys[credential.key_version].decrypt(
            credential.nonce, credential.encrypted_token, aad,
        ))

    def access(self, request):
        if not request.HasField("credential"):
            return None
        credential = request.credential
        access, _ = self.open(request.account_id, credential)
        if credential.expires_at and time() >= credential.expires_at:
            return None
        return access

    def renew(self, account, credential):
        access, refresh = self.open(account, credential)
        expires = credential.expires_at
        if expires and time() >= expires:
            if not refresh or not self.oauth:
                return None
            body = urlencode({
                "grant_type": "refresh_token", "refresh_token": refresh,
                "client_id": self.oauth["client_id"], "client_secret": self.oauth["client_secret"],
            }).encode()
            try:
                with build_opener(NoRedirect).open("https://oauth.yandex.ru/token", body, timeout=5) as response:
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
        return self.seal(account, access, refresh, expires)
