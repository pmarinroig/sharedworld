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

## Docker

For self-hosting the backend. If the image doesn't build or start, open an
issue, but I can't really help with domains, routers or Google Cloud setup. The
mod uses the public server by default, so you don't need this just to play.

From the repo root:

```bash
docker compose up --build
```

swcore listens on `127.0.0.1:8787`, with the normal Minecraft account login.
For storage, S3 linking works as is (the bucket endpoint has to be public
HTTPS). Google Drive needs your own OAuth client: set the `SW_GOOGLE_OAUTH_*`
variables, with `https://your.domain/storage/google/callback` as redirect URI.

### Public server

With a domain and port 443 open, swedge handles TLS through Let's Encrypt:

```bash
# .env, next to docker-compose.yml
SW_PUBLIC_BASE_URL=https://sharedworld.example.com
SW_SIGNING_SECRET=            # openssl rand -hex 32
SW_EDGE_TLS_LISTEN=0.0.0.0:443
SW_EDGE_ACME_DOMAINS=sharedworld.example.com
SW_EDGE_ACME_EMAIL=you@example.com
SW_EDGE_ACME_PROD=true        # without this you get staging certs
```

```yaml
# docker-compose.override.yml
services:
  swedge:
    ports:
      - "443:443"
```

```bash
docker compose --profile edge up --build -d
```

If you already have a reverse proxy (Caddy, nginx...), you don't need swedge,
just proxy to port 8787. It needs the original `Host` header,
`X-Forwarded-Proto`, WebSockets on `/ws` and a 100 MB body limit. If the proxy
is on another machine, set `SW_PUBLISH_ADDR` to the address 8787 should bind to.

Every player then has to set the backend URL in
`config/sharedworld-client.json`, with the game closed:

```json
{ "backend": { "baseUrl": "https://sharedworld.example.com" } }
```

For settings that aren't in `docker-compose.yml`, mount a `swcore.toml` (see
`ops/swcore.toml.example`) and set `SW_CONFIG` to its path. It has to be readable
by uid 10001. `SW_*` env vars override the file.

### Data

The database is in the `sw-data` volume. The Google/S3 credentials in it are
encrypted with `/keys/master.key`, which is generated on first start and lives in
`sw-keys`. Back up both, ideally in different places. swcore won't start if there
is a database but no key. `docker compose down -v` deletes both volumes.

### Dev

```bash
SW_DEV_PROFILE=true SW_ACTIVE_STORAGE_PROVIDER=r2 docker compose up --build
```

This enables dev auth and the mock Google OAuth. The dev auth secret is in this
repo, so don't expose it. The entrypoint exits if `SW_PUBLISH_ADDR` or
`SW_EDGE_PUBLISH_ADDR` isn't loopback.

`ops/docker/smoke-test.sh` builds the image and tests the setup (except TLS). It
also runs in GitHub Actions.

swctl: `docker compose exec -u sharedworld swcore swctl stats`

Without compose (the build context has to be the repo root, sw-db embeds the
migrations from `../backend`):

```bash
docker build -f packages/server/Dockerfile -t sharedworld-server .
docker run -d --name swcore -p 127.0.0.1:8787:8787 \
  -v sharedworld-data:/data -v sharedworld-keys:/keys sharedworld-server
```

## Conventions

- Every statement in `sw-db` has a static name; rows/steps/duration are recorded per
  statement and attributed to the HTTP route (`db_route_*` metrics).
- Worker migrations (`../backend/migrations/0001…`) are applied verbatim; box-only
  migrations live in `crates/sw-db/migrations/` starting at `0030`.
- Response shapes are owned by `sw-contracts`; anything typed loosely on the TS side stays
  `serde_json::Value` and is validated by the service exactly where the worker validates it.
- The TS name of each ported function appears in the Rust doc comment, so a diff against
  the worker is a grep away.
