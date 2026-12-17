FROM rust:1-alpine AS builder
RUN apk add --no-cache protoc \
    && mkdir /downloads \
    && chown 65532:65532 /downloads
WORKDIR /build
COPY Cargo.toml Cargo.lock build.rs ./
COPY migrations/ migrations/
COPY proto/ proto/
COPY src/ src/

FROM builder AS dev
RUN addgroup -S -g 65532 slopify \
    && adduser -S -D -u 65532 -G slopify -h /home/slopify slopify \
    && chown -R 65532:65532 /build
ENV CARGO_HOME=/home/slopify/.cargo
USER 65532:65532
RUN cargo build --locked --features swagger
CMD ["cargo", "run", "--locked", "--features", "swagger"]

FROM builder AS release-builder
# Rebuild the application even when copied sources predate the cached artifacts.
RUN --mount=type=cache,id=slopify-registry,target=/usr/local/cargo/registry \
    --mount=type=cache,id=slopify-git,target=/usr/local/cargo/git \
    --mount=type=cache,id=slopify-release,target=/build/target,sharing=locked \
    touch build.rs \
    && cargo build --locked --release \
    && cp target/release/slopify-server /slopify-server

FROM scratch AS release
USER 65532:65532
ENTRYPOINT ["/slopify-server"]
COPY --from=release-builder /slopify-server /slopify-server
COPY --from=release-builder --chown=65532:65532 /downloads/ /downloads/
