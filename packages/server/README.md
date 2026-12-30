# SharedWorld server (Rust)

The self-hosted SharedWorld backend: a 1:1 port of the Cloudflare worker in
`../backend` (same routes, bodies, error codes, WebSocket frames, SQL schema and
migrations) running on one box with SQLite. Clients cannot tell the two apart;
the Java integration suite and the two-client e2e run unchanged against either.

```
crates/
  sw-contracts   DTOs/constants transcribed from ../shared/src/{contracts,realtime,sync}.ts
  sw-db          rusqlite pool (single writer thread + readers), migrations, repository (SQL port)
  sw-core        domain: auth, worlds, members, session, snapshots, sync plan, storage (Drive/fs),
                 stamps, relay tokens, realtime (coordinator actors + gateway), jobs, config
  sw-http        axum router, auth extractors, error shapes, metrics middleware, /ws, IPC server,
                 testkit routes (feature `testkit`)
  sw-ipc         edge↔core protocol over Unix sockets (postcard frames) + process metrics
  sw-testkit     fake Google Drive, fixtures, integration-harness state (Bun harness parity)
  swcore         the core binary (HTTP/WS services, SQLite, coordinators, jobs)
  swedge         the edge binary (TLS via ACME, reverse proxy, WebSocket owner across core restarts)
  swctl          operator CLI (migrate, stats, import-d1, import-coordinators, encrypt-tokens, keys)
  sw-loadgen     load generator (N worlds × host + guests at scaled protocol cadences; see docs/box-load-profile.md)
ops/             systemd units, swcore.toml.example, litestream, Grafana compose + dashboard
```

Why two binaries: `swedge` owns the TLS listener and every client socket and is almost
never restarted; `swcore` carries all the logic and restarts in well under a second while
the edge holds the sockets, queues HTTP, and replays the open sockets to the new core.

## Develop

```bash
scripts/box-dev.sh                                        # local server on :8787 (--edge / --through-cf / --release)
scripts/box-check.sh                                      # fmt + clippy -D warnings + tests (from the workspace root)
scripts/test-mod-integration.sh                 # Java integration suite against swcore (default backend)
scripts/e2e/run-two-client-e2e.sh              # two real Minecraft clients against swcore (default backend)
scripts/manual-two-client.sh                   # two visible clients for a manual playtest (Rust backend by default)
BOX=deploy@host scripts/box-ops.sh top                              # remote ops over ssh (status/logs/migrate/stats/top)
```

Docs live in the workspace repo: `docs/deploy-box.md`, `docs/cutover-runbook.md`,
`docs/box-observability.md`; the protocol docs (`docs/protocol.md`, `docs/realtime.md`,
`docs/sync.md`) apply verbatim.

## Docker (swcore / swedge)

The multi-stage `Dockerfile` builds `swcore`, `swedge` and `swctl` into a
`debian:bookworm-slim` image running as a non-root `sharedworld` user. The build
context must be the repository root (`sw-db` embeds `../backend/migrations` and
`../backend/src/schema.sql` at compile time).

Local dev profile (dev auth + mock Google OAuth, filesystem blobs in `/data/blobs`,
SQLite in `/data/sharedworld.db`, HTTP on `http://localhost:8787`):

```bash
# From the repository root:
docker compose up --build

# With the swedge front door (plain HTTP on :8080, proxying to swcore over UDS
# and keeping client WebSockets open across swcore restarts):
docker compose --profile edge up --build

# Operator CLI (SW_DB_PATH is pre-set to /data/sharedworld.db in the image):
docker compose exec swcore swctl stats
docker compose run --rm swcore swctl master-key-gen
```

Production (disable the dev profile, mount a config based on
`ops/swcore.toml.example`, and point `SW_*` env overrides at your domain):

```yaml
# docker-compose.override.yml (or pass via -f)
services:
  swcore:
    environment:
      SW_DEV_PROFILE: "false"
      SW_PUBLIC_BASE_URL: https://api.example.com
      SW_ACTIVE_STORAGE_PROVIDER: google-drive
      SW_CONFIG: /etc/sharedworld/swcore.toml
      # Optional: auto-generated on first start if missing (not needed when
      # master_key_file is already set inside swcore.toml).
      SW_MASTER_KEY_FILE: /data/master.key
    volumes:
      - ./swcore.toml:/etc/sharedworld/swcore.toml:ro
```

Plain Docker without Compose also works (image defaults already set `SW_LISTEN=0.0.0.0:8787`,
`SW_DB_PATH=/data/sharedworld.db`, `SW_FS_BLOB_ROOT=/data/blobs`):

```bash
docker build -f packages/server/Dockerfile -t sharedworld-server .
docker volume create sharedworld-data
# Avoid bind-mount permission issues, or `chown 10001:10001` a host directory first.
docker run -d --name swcore -p 8787:8787 -v sharedworld-data:/data \
  -e SW_DEV_PROFILE=true -e SW_ACTIVE_STORAGE_PROVIDER=r2 \
  -e SW_PUBLIC_BASE_URL=http://localhost:8787 sharedworld-server
```

Notes:
- The container stops with `SIGINT` (`STOPSIGNAL SIGINT`) so `swcore` and `swedge`
  run their graceful-shutdown path on `docker stop`.
- Healthcheck hits `/healthz` on port `8787`; Prometheus metrics live on port
  `9464` (`swcore`) and `9465` (`swedge`).

## Conventions

- Every statement in `sw-db` has a static name; rows/steps/duration are recorded per
  statement and attributed to the HTTP route (`db_route_*` metrics).
- Worker migrations (`../backend/migrations/0001…`) are applied verbatim; box-only
  migrations live in `crates/sw-db/migrations/` starting at `0030`.
- Response shapes are owned by `sw-contracts`; anything typed loosely on the TS side stays
  `serde_json::Value` and is validated by the service exactly where the worker validates it.
- The TS name of each ported function appears in the Rust doc comment, so a diff against
  the worker is a grep away.
