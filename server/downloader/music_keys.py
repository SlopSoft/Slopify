"""Serialize host and downloader rotations and publish a complete key file."""
import fcntl
import json
import os
import secrets
import stat
import tempfile
import time
from pathlib import Path


def update(path, owner, *, create=False, rotate=False, interval=None, expected=None):
    # Lock the directory, since atomic replacement changes the file's inode.
    fd = os.open(path.parent, os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        fcntl.flock(fd, fcntl.LOCK_EX)
        now = int(time.time())
        try:
            meta = path.lstat()
        except FileNotFoundError:
            if not create:
                raise
            data = {"keys": {}}
        else:
            if not stat.S_ISREG(meta.st_mode) or meta.st_nlink != 1:
                raise ValueError("Invalid key file")
            data = json.loads(path.read_bytes())
            if expected is not None and not expected.items() <= data["keys"].items():
                raise ValueError("Key history missing or changed")
            created = data.get("rotated_at", int(meta.st_mtime))
            if not rotate and (interval is None or now < created + interval):
                return data
        version = max(map(int, data["keys"]), default=0) + 1
        if not 0 < version < 2**31:
            raise ValueError("Invalid key version")
        data["keys"][str(version)] = secrets.token_hex(32)
        data["rotated_at"] = now
        with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as tmp:
            try:
                tmp.write(json.dumps(data).encode())
                tmp.flush()
                if os.getuid() != owner:
                    os.fchown(tmp.fileno(), owner, -1)
                os.fsync(tmp.fileno())
                os.replace(tmp.name, path)
                os.fsync(fd)
            finally:
                Path(tmp.name).unlink(missing_ok=True)
        return data
    finally:
        os.close(fd)
