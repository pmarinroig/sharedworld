# syntax=docker/dockerfile:1
#
# SharedWorld backend (Rust) image: swcore + swedge + swctl.
#
# Build context MUST be the repository root (sw-db embeds
# packages/backend/migrations and packages/backend/src/schema.sql):
#   docker build -f packages/server/Dockerfile -t sharedworld-server .
# or use the root docker-compose.yml.

FROM rust:1-bookworm AS builder

# C toolchain for bundled SQLite (rusqlite) and mimalloc; already present in
# the official rust image, build-essential just guarantees make/gcc headers.
RUN apt-get update \
    && apt-get install -y --no-install-recommends build-essential pkg-config \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app
COPY packages/server /app/packages/server
# sw-db include_dir!/include_str! paths resolve to packages/backend/...
COPY packages/backend/migrations /app/packages/backend/migrations
COPY packages/backend/src/schema.sql /app/packages/backend/src/schema.sql

# Run from /app (not packages/server) so rustup ignores packages/server/rust-toolchain.toml
# and uses the toolchain baked into the base image.
RUN --mount=type=cache,target=/usr/local/cargo/registry,sharing=locked \
    --mount=type=cache,target=/usr/local/cargo/git,sharing=locked \
    --mount=type=cache,target=/app/packages/server/target,sharing=locked \
    cargo build --release --locked \
        --manifest-path packages/server/Cargo.toml \
        --bin swcore --bin swedge --bin swctl \
    && mkdir -p /out \
    && cp packages/server/target/release/swcore \
          packages/server/target/release/swedge \
          packages/server/target/release/swctl /out/


FROM debian:bookworm-slim AS runtime

RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates curl gosu \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 sharedworld \
    && useradd --uid 10001 --gid sharedworld --create-home --shell /usr/sbin/nologin sharedworld \
    && mkdir -p /data /keys /run/sharedworld /var/lib/sharedworld/acme \
    && chown -R sharedworld:sharedworld /data /keys /run/sharedworld /var/lib/sharedworld

COPY --from=builder /out/swcore /out/swedge /out/swctl /usr/local/bin/
COPY packages/server/ops/docker/entrypoint.sh /usr/local/bin/docker-entrypoint.sh
RUN chmod +x /usr/local/bin/docker-entrypoint.sh

# Container defaults: plain HTTP on :8787 (put swedge, Caddy or nginx in front),
# SQLite + filesystem blobs under /data, Prometheus metrics on :9464. The key that
# encrypts stored storage credentials lives in /keys, apart from the database.
ENV SW_LISTEN=0.0.0.0:8787 \
    SW_METRICS_LISTEN=0.0.0.0:9464 \
    SW_DB_PATH=/data/sharedworld.db \
    SW_FS_BLOB_ROOT=/data/blobs \
    SW_UDS_HTTP=/run/sharedworld/core-http.sock \
    SW_UDS_WS=/run/sharedworld/core-ws.sock \
    SW_LOG_JSON=true \
    RUST_LOG=info

VOLUME ["/data", "/keys"]
EXPOSE 8787 9464

# swcore and swedge graceful-shutdown on SIGINT (ctrl_c), not SIGTERM.
STOPSIGNAL SIGINT

HEALTHCHECK --interval=15s --timeout=3s --start-period=15s --start-interval=1s --retries=3 \
    CMD curl -fsS http://127.0.0.1:8787/healthz || exit 1

ENTRYPOINT ["/usr/local/bin/docker-entrypoint.sh"]
CMD ["swcore"]
