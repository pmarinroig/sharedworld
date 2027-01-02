#!/usr/bin/env bash
# Builds the image and checks that it starts and that the defaults are safe.
#   packages/server/ops/docker/smoke-test.sh
# Runs as its own compose project and removes its containers and volumes.
# Needs ports 8787, 8080 and 9464 free.
set -euo pipefail
cd "$(dirname "$0")/../../../.."

export COMPOSE_PROJECT_NAME=sharedworld-smoke
unset SW_CONFIG SW_MASTER_KEY_FILE SW_DEV_PROFILE SW_PUBLISH_ADDR SW_EDGE_PUBLISH_ADDR \
    SW_PUBLIC_BASE_URL SW_ACTIVE_STORAGE_PROVIDER

compose() { docker compose --env-file /dev/null --profile edge "$@"; }
in_core() { compose exec -T swcore "$@"; }
pass() { echo "ok: $*"; }
die() {
    echo "FAILED: $*" >&2
    compose logs --tail 40 >&2 || true
    exit 1
}
cleanup() { compose down --volumes --remove-orphans >/dev/null 2>&1 || true; }
trap cleanup EXIT
cleanup

up() {
    local out
    out=$(compose up -d --wait --wait-timeout 90 "$@" 2>&1) || die "$* did not become healthy: $out"
}
dev_login() {
    curl -s -X POST http://127.0.0.1:8787/auth/dev-complete -H 'content-type: application/json' \
        -d '{"playerUuid":"11111111111111111111111111111111","playerName":"Smoke","secret":"dev-secret"}' "$@"
}
worlds_status() {
    curl -s -o /dev/null -w '%{http_code}' -H "authorization: Bearer $1" http://127.0.0.1:8787/worlds
}
# Starts swcore with extra `compose run` options and prints its log.
# Fails if swcore exits within 5 seconds.
run_once() {
    local id state=running
    id=$(compose run -d --no-deps "$@" swcore 2>/dev/null | tail -1)
    for _ in $(seq 20); do
        state=$(docker inspect -f '{{.State.Status}}' "$id")
        [ "$state" = running ] || break
        sleep 0.25
    done
    docker logs "$id" 2>&1
    docker rm -fv "$id" >/dev/null
    [ "$state" = running ]
}

compose build swcore

# 1. Defaults.
up swcore
[ "$(compose port swcore 8787)" = 127.0.0.1:8787 ] || die "8787 is not bound to 127.0.0.1"
[ "$(dev_login -o /dev/null -w '%{http_code}')" = 404 ] || die "dev login is on by default"
[ "$(in_core stat -c '%U %a' /keys/master.key)" = "sharedworld 600" ] || die "master key missing or readable by others"
compose logs swcore | grep -q "tokens-at-rest encryption enabled" || die "the master key is not used"
[ "$(in_core stat -c %U /proc/1)" = sharedworld ] || die "swcore runs as root"
pass "safe defaults"

compose stop swcore >/dev/null 2>&1
compose logs swcore | grep -q "swcore shutting down" || die "swcore was killed instead of shutting down"
pass "clean shutdown"

# 2. The edge profile.
up swcore swedge
[ "$(compose port swedge 8080)" = 127.0.0.1:8080 ] || die "8080 is not bound to 127.0.0.1"
curl -fsS http://127.0.0.1:8080/healthz >/dev/null || die "swedge does not reach swcore"
compose exec -T -u sharedworld swedge touch /var/lib/sharedworld/acme/.probe || die "swedge cannot store certificates"
compose rm -sfv swedge >/dev/null 2>&1
pass "edge profile"

# 3. The dev profile. Data has to survive a new container.
export SW_DEV_PROFILE=true SW_ACTIVE_STORAGE_PROVIDER=r2
up swcore
token=$(dev_login | sed -n 's/.*"token":"\([^"]*\)".*/\1/p')
[ -n "$token" ] || die "dev login does not work in the dev profile"
up --force-recreate swcore
[ "$(worlds_status "$token")" = 200 ] || die "the session did not survive a new container"
[ "$(worlds_status nonsense)" = 401 ] || die "a made-up session was accepted"
pass "dev profile, data survives"

# 4. The dev profile must not start on a public address.
compose stop swcore >/dev/null 2>&1
for var in SW_PUBLISH_ADDR SW_EDGE_PUBLISH_ADDR; do
    if out=$(run_once -e "$var=0.0.0.0"); then die "dev profile started with $var=0.0.0.0"; fi
    grep -q "log in as any player" <<<"$out" || die "unexpected error: $out"
done
unset SW_DEV_PROFILE SW_ACTIVE_STORAGE_PROVIDER
pass "dev profile stays off the network"

# 5. The key path from a config file is used. A missing key stops the start.
compose run --rm --no-deps -T --entrypoint sh swcore -c \
    'swctl master-key-gen > /keys/own.key && chown sharedworld /keys/own.key && mv /keys/master.key /keys/moved.key
     echo "master_key_file = \"/keys/own.key\"" > /keys/swcore.toml' >/dev/null 2>&1
out=$(run_once -e SW_CONFIG=/keys/swcore.toml) || die "did not start with a config file: $out"
grep -q '/keys/own.key' <<<"$out" || die "master_key_file from the config was ignored: $out"
if out=$(run_once); then die "started without the key of an existing database"; fi
grep -q "key /keys/master.key is missing" <<<"$out" || die "unexpected error: $out"
pass "key handling"

echo "Docker smoke test passed."
