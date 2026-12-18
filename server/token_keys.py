"""Generate or rotate downloader keys without printing secret material."""
import argparse
import os
import stat
from pathlib import Path

from downloader.music_keys import update


def provision(directory, rotate=False):
    directory.mkdir(mode=0o700, exist_ok=True)
    owner = os.getuid() or 65532
    metadata = directory.lstat()
    if (not stat.S_ISDIR(metadata.st_mode) or metadata.st_uid not in (os.getuid(), owner)
            or metadata.st_mode & 0o077):
        raise SystemExit("Key directory must be private and owned by the downloader user")
    if metadata.st_uid != owner:
        os.chown(directory, owner, -1)
    return update(directory / "music_keys.json", owner, create=not rotate, rotate=rotate)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=["dev", "prod"])
    parser.add_argument("--rotate", action="store_true")
    args = parser.parse_args()
    provision(Path("config") / f"secrets-{args.mode}", args.rotate)
