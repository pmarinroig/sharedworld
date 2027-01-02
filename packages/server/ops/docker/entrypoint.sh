#!/bin/sh
# Entrypoint for the SharedWorld backend Docker image (swcore / swedge / swctl).
set -eu

fail() {
    echo "sharedworld: $*" >&2
    exit 1
}

# Empty / flag-only invocation -> default to swcore.
if [ "$#" -eq 0 ] || [ "${1#-}" != "$1" ]; then
    set -- swcore "$@"
fi

# The dev profile accepts a login secret that is public in this repository, so
# anyone who can reach the port can sign in as any player.
check_dev_profile() {
    [ "${SW_DEV_PROFILE:-false}" = "true" ] || return 0
    for addr in "${SW_PUBLISH_ADDR:-}" "${SW_EDGE_PUBLISH_ADDR:-}"; do
        case "$addr" in
            ""|127.*|localhost|::1|"[::1]") ;;
            *) fail "SW_DEV_PROFILE=true lets anyone log in as any player, so it only runs on 127.0.0.1 (got $addr)." ;;
        esac
    done
}

# Key that encrypts stored Google/S3 credentials. An explicit SW_MASTER_KEY_FILE
# wins, then master_key_file in the mounted config, then /keys/master.key.
prepare_master_key() {
    if [ -z "${SW_MASTER_KEY_FILE:-}" ]; then
        if [ -n "${SW_CONFIG:-}" ] && grep -Eq '^[[:space:]]*master_key_file[[:space:]]*=' "$SW_CONFIG"; then
            return 0
        fi
        export SW_MASTER_KEY_FILE=/keys/master.key
    fi
    [ ! -s "$SW_MASTER_KEY_FILE" ] || return 0
    # A new key cannot read credentials encrypted with a lost one.
    if [ -s "${SW_DB_PATH:-/data/sharedworld.db}" ]; then
        fail "the database exists but its key $SW_MASTER_KEY_FILE is missing. Restore the key from your backup. If it is lost, create one with 'swctl master-key-gen'; players then have to connect their storage again."
    fi
    mkdir -p "$(dirname "$SW_MASTER_KEY_FILE")"
    (umask 077 && swctl master-key-gen > "$SW_MASTER_KEY_FILE")
    chown sharedworld:sharedworld "$SW_MASTER_KEY_FILE"
    echo "sharedworld: created $SW_MASTER_KEY_FILE. Back it up separately from the database." >&2
}

case "$1" in
    swcore|swedge|swctl)
        if [ "$1" = "swcore" ]; then
            check_dev_profile
        fi
        if [ "$(id -u)" = "0" ]; then
            for dir in /data /keys /run/sharedworld /var/lib/sharedworld "${SW_FS_BLOB_ROOT:-/data/blobs}"; do
                mkdir -p "$dir"
                chown sharedworld:sharedworld "$dir"
            done
            if [ "$1" = "swcore" ]; then
                prepare_master_key
            fi
            exec gosu sharedworld "$@"
        fi
        ;;
esac

exec "$@"
