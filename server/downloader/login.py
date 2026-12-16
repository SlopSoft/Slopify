from threading import Lock
from time import monotonic

from downloader_pb2 import LoginStatus
from yandex_music import Client
from yandex_music.exceptions import DeviceAuthError


class MusicLogin:
    """One server-wide connection. Only the initiating admin session can poll."""

    def __init__(self, configured_token):
        self.configured = configured_token
        self.access = None
        self.expires = None
        self.pending = None
        self.lock = Lock()

    @property
    def token(self):
        if self.expires is not None and monotonic() >= self.expires:
            return self.configured
        return self.access or self.configured

    def handle(self, action, session):
        if not session or action not in {"status", "start", "poll", "cancel", "disconnect"}:
            return LoginStatus(state="invalid")
        if not self.lock.acquire(blocking=False):
            return LoginStatus(state="busy")
        try:
            if self.configured:
                return LoginStatus(state="configured")
            if action == "disconnect":
                self.pending = self.access = self.expires = None
            if self.token:
                return LoginStatus(state="connected")
            if self.pending and monotonic() >= self.deadline:
                self.pending = None
            if self.pending and session != self.owner:
                return LoginStatus(state="busy")
            if action == "cancel":
                self.pending = None
            if action == "start" and not self.pending:
                self.client = Client()
                code = self.client.request_device_code(device_name="Slopify")
                if code.verification_url.rstrip("/") not in {"https://ya.ru/device", "https://oauth.yandex.ru/device"}:
                    return LoginStatus(state="unavailable")
                self.owner = session
                self.deadline = monotonic() + code.expires_in
                self.next_poll = monotonic() + max(1, code.interval)
                self.pending = code
            if not self.pending:
                return LoginStatus(state="expired" if action == "poll" else "idle")
            if action == "poll" and monotonic() >= self.next_poll:
                self.next_poll = monotonic() + max(1, self.pending.interval)
                result = self.client.poll_device_token(self.pending.device_code)
                if result:
                    self.pending = None
                    status = Client(result.access_token).account_status(timeout=4)
                    if not result.access_token or not status or not status.account or not status.account.uid:
                        return LoginStatus(state="denied")
                    self.expires = monotonic() + result.expires_in if result.expires_in else None
                    self.access = result.access_token
                    return LoginStatus(state="connected")
            return LoginStatus(
                state="pending", user_code=self.pending.user_code,
                interval=max(1, self.pending.interval), remaining=max(0, int(self.deadline - monotonic())),
            )
        except DeviceAuthError:
            self.pending = None
            return LoginStatus(state="denied")
        except Exception:
            # Provider errors can contain credentials. Do not send or log details.
            return LoginStatus(state="unavailable")
        finally:
            self.lock.release()
