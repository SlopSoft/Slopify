"""Generate or rotate downloader keys without printing secret material."""
import argparse
import json
import os
import secrets
import stat
import tempfile
from pathlib import Path


def provision(directory, rotate=False):
    directory.mkdir(mode=0o700, exist_ok=True)
    metadata = directory.lstat()
    if (not stat.S_ISDIR(metadata.st_mode) or metadata.st_uid != os.getuid()
            or metadata.st_mode & 0o077):
        raise SystemExit("Key directory must be private and owned by the current user")
    path = directory / "music_keys.json"
    if path.is_symlink():
        raise SystemExit("Key file must not be a symlink")
    if path.exists() and not rotate:
        return
    if rotate:
        data = json.loads(path.read_bytes())
        version = max(map(int, data["keys"])) + 1
    else:
        data = {"keys": {}}
        version = 1
    data["keys"][str(version)] = secrets.token_hex(32)
    # Compose bind-mounts only this file for the unprivileged downloader UID.
    # Host access is restricted by the enclosing 0700 directory.
    with tempfile.NamedTemporaryFile(dir=directory, delete=False) as tmp:
        tmp.write(json.dumps(data).encode())
        tmp.flush()
        os.fchmod(tmp.fileno(), 0o444)
        os.fsync(tmp.fileno())
        if rotate:
            os.replace(tmp.name, path)
        else:
            os.link(tmp.name, path)
            os.unlink(tmp.name)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=["dev", "prod"])
    parser.add_argument("--rotate", action="store_true")
    args = parser.parse_args()
    provision(Path("config") / f"secrets-{args.mode}", args.rotate)
