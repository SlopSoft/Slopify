"""Release API contract on disposable PostgreSQL, synthetic files and local gRPC."""

import json
import re
import secrets
import socket
import subprocess
import sys
import time
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from http.client import HTTPConnection
from pathlib import Path
from tempfile import TemporaryDirectory

import grpc

SERVER = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SERVER / "proto"))
pb, rpc = grpc.protos_and_services("downloader.proto")

AUDIO = bytes.fromhex("ff fb 90 64") + bytes(12)
VIDEO = "TestVideo_1"
IMPORT = f"/library/imports/youtube_music/{VIDEO}"


class Downloader(rpc.DownloaderServicer):
    def __init__(self):
        self.downloads = Counter()

    def MusicKeyVersion(self, request, context):
        return pb.KeyVersion(version=1)

    def ArtistPhoto(self, request, context):
        context.abort(grpc.StatusCode.NOT_FOUND, "no photo")

    def SearchYandex(self, request, context):
        context.abort(grpc.StatusCode.UNAVAILABLE, "offline")

    def Search(self, request, context):
        return pb.SearchResponse(
            results=[
                pb.SearchResult(video_id=VIDEO, title="Example", artist="Artist"),
            ]
        )

    def Download(self, request, context):
        self.downloads[request.video_id] += 1
        if request.video_id != VIDEO:
            context.abort(grpc.StatusCode.NOT_FOUND, "missing")
        yield pb.DownloadPart(
            metadata=pb.TrackMetadata(
                artist="Artist",
                title="Example",
                album="Imported",
                year=2025,
                number=1,
            )
        )
        yield pb.DownloadPart(audio=AUDIO)


def output(*args):
    return subprocess.check_output(args, text=True, timeout=60).strip()


@contextmanager
def database(work):
    password = secrets.token_hex(16)
    password_file = work / "password"
    password_file.write_text(password + "\r\n")
    container = output(
        "docker",
        "run",
        "--rm",
        "-d",
        "-p",
        "127.0.0.1::5432",
        "-e",
        f"POSTGRES_PASSWORD={password}",
        "-e",
        "POSTGRES_DB=slopify",
        "postgres:18-alpine",
    )
    try:
        port = output("docker", "port", container, "5432/tcp").split(":")[-1]
        ready = ["docker", "exec", container, "pg_isready", "-qh", "127.0.0.1", "-U", "postgres"]
        for _ in range(60):
            if subprocess.call(ready, timeout=5) == 0:
                break
            time.sleep(0.25)
        else:
            raise TimeoutError("PostgreSQL startup")

        def sql(query):
            return output(
                "docker",
                "exec",
                container,
                "psql",
                "-U",
                "postgres",
                "-d",
                "slopify",
                "-Atqc",
                query,
            )

        yield {"POSTGRES_PASSWORD_FILE": str(password_file), "PGPORT": port}, sql
    finally:
        output("docker", "rm", "-f", container)


@contextmanager
def api(binary, work, database_env, root=None, endpoint=None):
    # Never inherit production paths, endpoints or libpq settings.
    env = {**database_env, "SLOPIFY_LISTEN_ADDR": "127.0.0.1:0"}
    if root:
        env["SLOPIFY_LIBRARY_DIR"] = str(root)
        env["SLOPIFY_DOWNLOAD_ARCHIVE"] = str(work / "archive")
    if endpoint:
        env["SLOPIFY_DOWNLOADER_ENDPOINT"] = endpoint
    log = work / "api.log"
    with (
        log.open("w") as stream,
        subprocess.Popen(
            [binary],
            env=env,
            stdout=stream,
            stderr=stream,
        ) as process,
    ):
        try:
            for _ in range(300):
                if process.poll() is not None:
                    raise RuntimeError("API exited during startup")
                match = re.search(r"Listening on 127\.0\.0\.1:(\d+)\n", log.read_text())
                if match:
                    yield Client(int(match[1]))
                    return
                time.sleep(0.05)
            raise TimeoutError("API startup")
        finally:
            process.kill()


class Client:
    def __init__(self, port):
        self.port = port
        self.token = None

    def request(self, method, path, status=200, data=None, headers=None):
        actual, fields, body = self.send(method, path, data, headers)
        assert actual == status, (method, path, actual, status)
        return fields, body

    def send(self, method, path, data=None, headers=None):
        fields = {"User-Agent": "contract", **(headers or {})}
        if self.token:
            fields["Authorization"] = f"Bearer {self.token}"
        if data is not None:
            data = json.dumps(data)
            fields["Content-Type"] = "application/json"
        connection = HTTPConnection("127.0.0.1", self.port, timeout=15)
        try:
            connection.request(method, path, data, fields)
            response = connection.getresponse()
            return response.status, response.headers, response.read()
        finally:
            connection.close()

    def import_track(self, path=IMPORT):
        headers, body = self.request("PUT", path)
        assert headers["Content-Type"] == "application/x-ndjson"
        assert body.endswith(b"\n")
        events = [json.loads(line) for line in body.splitlines()]
        assert all("received" in e and not {"error", "track_id"} & e.keys() for e in events[:-1])
        return events[-1]


def check_routes(client):
    paths = json.loads((SERVER / "src/openapi.json").read_text())["paths"]
    methods = {"get", "post", "put", "head", "delete", "patch"}
    # Probe without credentials. A missing route/method yields 404/405.
    for path, spec in paths.items():
        for method in methods.intersection(spec):
            status, _, _ = client.send(method.upper(), path.replace("{id}", "1"))
            assert status in (200, 400, 401, 415, 422), (method, path, status)
    client.request("GET", "/openapi.json", 404)


def check_auth(client, setup_code):
    def race(path, data, rejected):
        with ThreadPoolExecutor(2) as threads:
            results = threads.map(lambda _: client.send("POST", path, data)[0], range(2))
            assert sorted(results) == [201, rejected]

    credentials = {"username": "alice", "password": secrets.token_hex(16)}
    client.request("POST", "/setup", 422, {**credentials, "code": "", "username": "a"})
    client.request("POST", "/setup", 403, {**credentials, "code": ""})
    race("/setup", {**credentials, "code": setup_code}, 409)
    client.request("POST", "/session", 401, {**credentials, "username": "unknown"})
    client.request("POST", "/session", 401, {**credentials, "password": "wrong"})
    client.request("POST", "/session", 422, {**credentials, "extra": "unexpected"})
    client.request("POST", "/library/albums/1/edit", 401)
    _, body = client.request("POST", "/session", 201, credentials)
    client.token = json.loads(body)["token"]
    _, body = client.request("POST", "/invitations", 201)
    invitation = json.loads(body)["code"]
    # The name conflict rolls back consumption. Two subsequent requests share one code.
    client.request("POST", "/accounts", 409, {**credentials, "code": invitation})
    guest = {"username": "guest", "password": secrets.token_hex(16)}
    race("/accounts", {**guest, "code": invitation}, 403)
    other = Client(client.port)
    _, body = other.request("POST", "/session", 201, guest)
    other.token = json.loads(body)["token"]
    other.request("POST", "/invitations", 403)
    other.request("POST", "/library/albums/1/edit", 403)
    _, body = client.request("POST", "/session/qr", 201)
    qr = json.loads(body)
    race("/session/qr/redeem", qr, 401)
    return (
        credentials["password"],
        guest["password"],
        client.token,
        other.token,
        invitation,
        qr["code"],
    )


def check_media(client):
    path = "/library/tracks/1/audio"
    headers, body = client.request("GET", path, 206, headers={"Range": "bytes=1-3"})
    assert headers["Content-Range"] == "bytes 1-3/16" and body == AUDIO[1:4]
    headers, body = client.request("GET", path, 416, headers={"Range": "bytes=16-"})
    assert headers["Content-Range"] == "bytes */16" and not body
    _, body = client.request("GET", path, headers={"Range": "bytes=1-3", "If-Range": "old"})
    assert body == AUDIO
    headers, body = client.request("HEAD", path)
    assert headers["Content-Length"] == "16" and not body


def check_import(client):
    headers, body = client.request("POST", "/search/online", data={"query": "Example"})
    assert headers["Cache-Control"] == "no-store"
    assert json.loads(body) == {
        "unavailable": "Яндекс Музыка",
        "results": [
            {
                "id": f"youtube_music/{VIDEO}",
                "source": "YouTube Music",
                "title": "Example",
                "artist": "Artist",
            }
        ],
    }
    client.request("PUT", "/library/imports/youtube_music/invalid", 422)
    assert client.import_track("/library/imports/youtube_music/MissingId_1") == {"error": 404}
    _, body = client.request("GET", f"/search/youtube_music/{VIDEO}/audio")
    assert body == AUDIO
    with ThreadPoolExecutor(2) as threads:
        first, second = threads.map(lambda _: client.import_track(), range(2))
    assert first == second and set(first) == {"album", "track_id"}
    assert first["album"]["title"] == "Imported"
    return first


def check_recovery(binary, work, env, root, endpoint, sql, token, track_id):
    relative = "Local/[2025] Collection/[01] Track 1.mp3"
    original = root / relative
    stage = root / ".slopify-staging" / "edit-test"
    journal = f"""INSERT INTO pending_library_edit(stage,originals,replacements)
                  VALUES ('edit-test', ARRAY['{relative}'], '{{}}')"""

    # Journal persisted before any file was moved.
    sql(journal)
    with api(binary, work, env, root, endpoint):
        assert original.read_bytes() == AUDIO
        assert sql("SELECT count(*) FROM pending_library_edit") == "0"

    # A user file at the original path must stop startup before scan and cleanup.
    sql(journal)
    stage.mkdir()
    backup = stage / "old-0"
    original.rename(backup)
    original.write_bytes(b"unrelated")
    try:
        with api(binary, work, env, root, endpoint):
            raise AssertionError("Startup should stop on conflict")
    except RuntimeError:
        log = (work / "api.log").read_text()
        assert "action=recover_edits status=error" in log and "action=scan_library" not in log
    assert backup.read_bytes() == AUDIO and original.read_bytes() == b"unrelated"
    original.unlink()
    with api(binary, work, env, root, endpoint):
        assert original.read_bytes() == AUDIO and not stage.exists()

    # With no pending journal, stale staging must never replace a committed file.
    stage.mkdir()
    backup.write_bytes(b"obsolete")
    imported = Path("Artist/[2025] Imported/[01] Example.mp3")
    archive = work / "archive" / imported
    archive.parent.mkdir(parents=True)
    (root / imported).rename(archive)
    with api(binary, work, env, root, endpoint) as client:
        client.token = token
        assert original.read_bytes() == AUDIO and not stage.exists()
        assert client.request("GET", f"/library/tracks/{track_id}/audio")[1] == AUDIO
        assert sql(f"SELECT audio_path FROM tracks WHERE id={track_id}") == f"/downloads/{imported}"
    with api(binary, work, env, work / "unreadable"):
        assert sql("SELECT count(*) FROM tracks") == "11"


def check(binary, work, endpoint, downloader):
    root = work / "library"
    album = root / "Local" / "[2025] Collection"
    album.mkdir(parents=True)
    for i in range(1, 11):
        (album / f"[{i:02}] Track {i}.mp3").write_bytes(AUDIO)
    empty = work / "empty"
    empty.write_bytes(b"\r\n")
    for settings, reason in [
        ({}, "POSTGRES_PASSWORD_FILE is required"),
        ({"POSTGRES_PASSWORD_FILE": str(empty)}, "PostgreSQL password is empty"),
    ]:
        result = subprocess.run([binary], env=settings, capture_output=True, text=True, timeout=5)
        assert result.returncode != 0 and reason in result.stderr

    with database(work) as (env, sql):
        with api(binary, work, env, endpoint=endpoint) as client:
            client.request("GET", "/health")
            client.request("POST", "/search/online", 404)

        with api(binary, work, env, root) as client:
            client.request("GET", "/health")
            client.request("POST", "/search/online", 404)
            assert sql("SELECT count(*) FROM _sqlx_migrations WHERE success") == str(
                len(list((SERVER / "migrations").glob("*.sql")))
            )
            private = check_auth(client, sql("SELECT code FROM admin_setup"))
            token = client.token
            check_media(client)
        log = (work / "api.log").read_text()
        assert 'action=login ip_address=127.0.0.1 user_agent="contract" user_id=1' in log
        assert all(secret not in log for secret in private)

        # Reserve a port without listening. Local routes must still serve requests.
        with socket.socket() as offline:
            offline.bind(("127.0.0.1", 0))
            unavailable = f"http://127.0.0.1:{offline.getsockname()[1]}"
            with api(binary, work, env, root, unavailable) as client:
                client.token = token
                client.request("POST", "/search/online", 502, {"query": "Example"})
                check_media(client)

        with api(binary, work, env, root, endpoint) as client:
            check_routes(client)
            client.token = token
            result = check_import(client)
        with api(binary, work, env, root, endpoint) as client:
            client.token = token
            assert client.import_track() == result
            assert downloader.downloads == {VIDEO: 1, "MissingId_1": 1}
        check_recovery(binary, work, env, root, endpoint, sql, token, result["track_id"])


def main():
    if not __debug__:
        raise RuntimeError("Assertions must be enabled")
    binary = Path(sys.argv[1]).resolve()
    downloader = Downloader()
    with TemporaryDirectory() as work, ThreadPoolExecutor(4) as threads:
        service = grpc.server(threads)
        rpc.add_DownloaderServicer_to_server(downloader, service)
        port = service.add_insecure_port("127.0.0.1:0")
        service.start()
        try:
            check(binary, Path(work), f"http://127.0.0.1:{port}", downloader)
        finally:
            service.stop(0).wait()
    print("API contract passed")


if __name__ == "__main__":
    main()
