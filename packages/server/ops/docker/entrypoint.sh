#!/bin/sh
# Entrypoint for the SharedWorld backend Docker image (swcore / swedge / swctl).
set -eu

# Empty / flag-only invocation -> default to swcore.
if [ "$#" -eq 0 ] || [ "${1#-}" != "$1" ]; then
    set -- swcore "$@"
fi

case "$1" in
    swcore|swedge|swctl)
        if [ "$(id -u)" = "0" ]; then
            mkdir -p /data /run/sharedworld
            chown sharedworld:sharedworld /data /run/sharedworld

            if [ -n "${SW_FS_BLOB_ROOT:-}" ]; then
                mkdir -p "$SW_FS_BLOB_ROOT" 2>/dev/null || true
                chown sharedworld:sharedworld "$SW_FS_BLOB_ROOT" 2>/dev/null || true
            fi

            # Optional tokens-at-rest master key bootstrap:
            #   -e SW_MASTER_KEY_FILE=/data/master.key
            # Generates the key on first start and points a minimal TOML config
            # at it when the operator did not mount an SW_CONFIG file. swcore
            # merges that TOML over Config::default() and then applies SW_* env.
            if [ "$1" = "swcore" ] && [ -n "${SW_MASTER_KEY_FILE:-}" ]; then
                if [ ! -s "$SW_MASTER_KEY_FILE" ]; then
                    mkdir -p "$(dirname "$SW_MASTER_KEY_FILE")"
                    (umask 077 && swctl master-key-gen > "$SW_MASTER_KEY_FILE")
                    chown sharedworld:sharedworld "$SW_MASTER_KEY_FILE"
                fi
                if [ -z "${SW_CONFIG:-}" ] || [ ! -f "${SW_CONFIG:-}" ]; then
                    (umask 077 && printf 'master_key_file = "%s"\n' "$SW_MASTER_KEY_FILE" > /tmp/swcore.docker.toml)
                    chown sharedworld:sharedworld /tmp/swcore.docker.toml
                    export SW_CONFIG=/tmp/swcore.docker.toml
                fi
            fi

            exec gosu sharedworld "$@"
        fi
        ;;
esac

exec "$@"
