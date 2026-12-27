FROM ghcr.io/astral-sh/uv:python3.15-alpine AS base
WORKDIR /app
ENV UV_PYTHON_DOWNLOADS=never UV_LINK_MODE=copy PYTHONUNBUFFERED=1

FROM base AS source
COPY downloader/pyproject.toml downloader/uv.lock ./

FROM source AS lint
RUN --mount=type=cache,id=slopify-uv,target=/root/.cache/uv \
    uv sync --locked --only-group dev
COPY downloader/music_keys.py downloader/vault.py downloader/login.py downloader/playlists.py downloader/lyrics.py downloader/catalog.py downloader/music_search.py downloader/music_release.py downloader/sources.py downloader/media.py downloader/worker.py downloader/test_sources.py downloader/test_media.py downloader/test_worker.py ./
RUN .venv/bin/ruff check

FROM source AS build
RUN --mount=type=cache,id=slopify-uv,target=/root/.cache/uv \
    uv sync --locked --only-group build
COPY proto/downloader.proto /proto/downloader.proto
RUN .venv/bin/python -m grpc_tools.protoc -I/proto --python_out=. --grpc_python_out=. /proto/downloader.proto

FROM source AS runtime
RUN --mount=type=cache,id=slopify-uv,target=/root/.cache/uv \
    uv sync --locked --no-default-groups

FROM base AS app
RUN apk add --no-cache ffmpeg nodejs
COPY --from=runtime /app/ /app/
COPY --from=build /app/downloader_pb2.py /app/downloader_pb2_grpc.py ./
COPY downloader/music_keys.py downloader/vault.py downloader/login.py downloader/playlists.py downloader/lyrics.py downloader/catalog.py downloader/music_search.py downloader/music_release.py downloader/sources.py downloader/media.py downloader/worker.py ./
ENV PATH="/app/.venv/bin:$PATH"
USER 65532:65532

FROM app AS test
COPY downloader/test_sources.py downloader/test_media.py downloader/test_worker.py ./
RUN .venv/bin/python -m unittest -q

FROM app AS release
CMD ["/app/.venv/bin/python", "worker.py"]
