#!/bin/sh
# Entrypoint for the Neezer image.
#
# Two ways to configure the container:
#   1. Env vars (great for docker compose / .env) — this script renders
#      /tmp/neezer.conf from them. neezer reads "neezer.conf" from the
#      working dir (/data) last, so it overrides the baked /etc/neezer.
#   2. Mount your own file at /etc/neezer (set no Deezer/DB env vars).
#
# It also auto-creates an admin user on first boot when NEEZER_ADMIN_USER and
# NEEZER_ADMIN_PASSWORD are set (idempotent).
set -e
umask 077

# Pre-rebrand environment names are still honoured: an existing compose file,
# systemd unit or .env written before the rename must keep configuring the same
# deployment. NEEZER_* wins when both are set.
[ -n "${SUPYSONIC_CONFIG:-}" ] && [ -z "${NEEZER_CONFIG:-}" ] && NEEZER_CONFIG="$SUPYSONIC_CONFIG"
[ -n "${SUPYSONIC_ADMIN_USER:-}" ] && [ -z "${NEEZER_ADMIN_USER:-}" ] && NEEZER_ADMIN_USER="$SUPYSONIC_ADMIN_USER"
[ -n "${SUPYSONIC_ADMIN_PASSWORD:-}" ] && [ -z "${NEEZER_ADMIN_PASSWORD:-}" ] && NEEZER_ADMIN_PASSWORD="$SUPYSONIC_ADMIN_PASSWORD"
[ -n "${SUPYSONIC_PROXY_HOPS:-}" ] && [ -z "${NEEZER_PROXY_HOPS:-}" ] && NEEZER_PROXY_HOPS="$SUPYSONIC_PROXY_HOPS"
[ -n "${SUPYSONIC_SESSION_COOKIE_SECURE:-}" ] && [ -z "${NEEZER_SESSION_COOKIE_SECURE:-}" ] \
    && NEEZER_SESSION_COOKIE_SECURE="$SUPYSONIC_SESSION_COOKIE_SECURE"

# Where the music goes when no configuration names a folder: the volume, never
# the container's own disk (read by neezer/archiveroot.py, last of all).
export NEEZER_DEFAULT_ARCHIVE_DIR="${NEEZER_DEFAULT_ARCHIVE_DIR:-/data/archive}"

mkdir -p /data/db /data/cache /data/archive 2>/dev/null || true

# Rendered per CONTAINER, not on the shared /data volume, and pointed at with
# NEEZER_CONFIG (read last, so it wins over every discovered file).
#
# It used to live at /data/supysonic.conf. The app and the optional daemon mount
# the same volume, so they raced to write that one file from two different
# environments — and since the [base] section is only emitted when DATABASE_URI
# is set, a daemon started without it rewrote the file WITHOUT the database URI.
# Both processes then fell back to the password baked into /etc/neezer and
# died with "password authentication failed for user supysonic", having changed
# nothing themselves.
#
# /tmp, not /run: /tmp exists and is writable in every image and under every
# user the container may be run as. Creating a directory under /run needs root,
# and when that silently failed the config could not be written at all — which
# is far worse than the problem it was fixing, because a process with no config
# falls back to a DIFFERENT, EMPTY database and looks like it lost your data.
CONF="${NEEZER_CONFIG:-/tmp/neezer.conf}"
export NEEZER_CONFIG="$CONF"

render_config() {
    # The two Android apps' versions this image expects clients to run. Both
    # default to the image's own release (baked as APP_VERSION on tagged
    # builds), since all three are built from the same tag. They are SEPARATE
    # channels: the WebView app only ever receives neezer.apk, the native one
    # only neezer-native*.apk.
    ANDROID_VERSION="${ANDROID_VERSION_NAME:-$APP_VERSION}"
    ANDROID_NATIVE_VERSION="${ANDROID_NATIVE_VERSION_NAME:-$APP_VERSION}"

    # Only generate when env-driven config is requested.
    [ -n "$DEEZER_ARL" ] || [ -n "$DATABASE_URI" ] \
        || [ -n "$NEEZER_PROXY_HOPS" ] || [ -n "$NEEZER_SESSION_COOKIE_SECURE" ] \
        || [ -n "$ANDROID_VERSION" ] || [ -n "$ANDROID_NATIVE_VERSION" ] \
        || [ -n "$ANDROID_DOWNLOAD_URL" ] \
        || [ -n "$NEEZER_ARCHIVE_DIR" ] || [ -n "$DEEZER_ARCHIVE_DIR" ] \
        || [ -n "$DEEZER_SCAN_LOCAL" ] || [ -n "$DEEZER_SYNC_AT" ] \
        || return 0

    {
        if [ -n "$DATABASE_URI" ] || [ -n "$NEEZER_ARCHIVE_DIR" ]; then
            printf '[base]\n'
            [ -n "$DATABASE_URI" ] && printf 'database_uri = %s\n' "$DATABASE_URI"
            [ -n "$NEEZER_ARCHIVE_DIR" ] && printf 'archive_dir = %s\n' "$NEEZER_ARCHIVE_DIR"
            printf '\n'
        fi
        # Reverse-proxy / TLS hardening (off unless explicitly set).
        if [ -n "$NEEZER_PROXY_HOPS" ] || [ -n "$NEEZER_SESSION_COOKIE_SECURE" ] \
           || [ -n "$ANDROID_VERSION" ] || [ -n "$ANDROID_NATIVE_VERSION" ] \
           || [ -n "$ANDROID_DOWNLOAD_URL" ]; then
            printf '[webapp]\n'
            [ -n "$NEEZER_PROXY_HOPS" ] && printf 'proxy_fix_hops = %s\n' "$NEEZER_PROXY_HOPS"
            [ -n "$NEEZER_SESSION_COOKIE_SECURE" ] && printf 'session_cookie_secure = %s\n' "$NEEZER_SESSION_COOKIE_SECURE"
            [ -n "$ANDROID_VERSION" ] && printf 'android_version = %s\n' "$ANDROID_VERSION"
            [ -n "$ANDROID_NATIVE_VERSION" ] && printf 'android_native_version = %s\n' "$ANDROID_NATIVE_VERSION"
            [ -n "$ANDROID_DOWNLOAD_URL" ] && printf 'android_url = %s\n' "$ANDROID_DOWNLOAD_URL"
            printf '\n'
        fi
        if [ -n "$DEEZER_ARL" ]; then
            printf '[deezer]\n'
            printf 'enabled = %s\n' "${DEEZER_ENABLED:-yes}"
            printf 'arl = %s\n' "$DEEZER_ARL"
            printf 'archive_dir = %s\n' "${DEEZER_ARCHIVE_DIR:-/data/archive}"
            printf 'default_quality = %s\n' "${DEEZER_QUALITY:-FLAC}"
            printf 'sync_user = %s\n' "${DEEZER_SYNC_USER:-${NEEZER_ADMIN_USER:-admin}}"
            printf 'scan_local = %s\n' "${DEEZER_SCAN_LOCAL:-yes}"
            printf 'preload = %s\n' "${DEEZER_PRELOAD:-yes}"
            [ -n "$DEEZER_SYNC_AT" ] && printf 'sync_at = %s\n' "$DEEZER_SYNC_AT"
            printf '\n'
        elif [ -n "$DEEZER_ARCHIVE_DIR" ] || [ -n "$DEEZER_SCAN_LOCAL" ] || [ -n "$DEEZER_SYNC_AT" ]; then
            # No ARL: these are about the archive, not about the account. Only
            # what was SET is written, so a mounted file keeps its own values.
            printf '[deezer]\n'
            [ -n "$DEEZER_ARCHIVE_DIR" ] && printf 'archive_dir = %s\n' "$DEEZER_ARCHIVE_DIR"
            [ -n "$DEEZER_SCAN_LOCAL" ] && printf 'scan_local = %s\n' "$DEEZER_SCAN_LOCAL"
            [ -n "$DEEZER_SYNC_AT" ] && printf 'sync_at = %s\n' "$DEEZER_SYNC_AT"
            printf '\n'
        fi
    } >"$CONF" || {
        echo "FATAL: cannot write $CONF." >&2
        echo "       Refusing to start: without it this process would use a" >&2
        echo "       different database and look like it lost your library." >&2
        exit 1
    }
    # The file holds the ARL — a full-account Deezer credential. Default umask
    # 022 left it world-readable on a shared volume.
    chmod 600 "$CONF"
    echo "Rendered $CONF from environment."

    # Say which database this process will use, with the password redacted. A
    # container whose DATABASE_URI is unset silently inherits the one baked into
    # /etc/neezer — which carries a placeholder password — and the only sign
    # of it used to be a psycopg2 traceback that named neither the config file
    # nor the reason.
    if [ -n "$DATABASE_URI" ]; then
        echo "Database: $(redact_uri "$DATABASE_URI")"
    else
        echo "Database: DATABASE_URI is unset; falling back to /etc/neezer." >&2
        echo "          Set it on THIS service if it should talk to your own DB." >&2
    fi
}

assert_real_database() {
    # Ask neezer itself which database it resolved — the truth, not what we
    # think we wrote. Its built-in fallback is a SQLite file in a TEMP dir: a
    # brand new, empty database that every user account and playlist is missing
    # from. Booting onto it is indistinguishable from having lost everything, so
    # a container must refuse rather than come up looking wiped.
    uri=$(neezer-cli db uri 2>/dev/null) || uri=""
    if [ -z "$uri" ]; then
        return 0  # older CLI without the subcommand: nothing to check
    fi
    case "$uri" in
        sqlite:///tmp/* | sqlite:////tmp/* | sqlite:///var/tmp/* | sqlite:////var/tmp/*)
            echo "FATAL: no usable configuration was found." >&2
            echo "       neezer resolved a throwaway database ($uri)," >&2
            echo "       which is EMPTY — your real data is untouched, this" >&2
            echo "       process simply cannot see it. Check DATABASE_URI on" >&2
            echo "       this service and that $CONF is writable." >&2
            exit 1
            ;;
    esac
    echo "Database in use: $(redact_uri "$uri")"
}

redact_uri() {
    # scheme://user:secret@host/db -> scheme://user:***@host/db
    echo "$1" | sed -E 's#(://[^:/@]+):[^@]*@#\1:***@#'
}

LEGACY_SQLITE=/data/db/supysonic.db

auto_migrate() {
    # One-shot, transparent SQLite -> external DB migration. Triggers only when
    # the deployment has switched DATABASE_URI to Postgres/MySQL *and* a legacy
    # SQLite database with data is still on the volume.
    [ -n "$DATABASE_URI" ] || return 0
    case "$DATABASE_URI" in
        sqlite*) return 0 ;;  # still on SQLite, nothing to migrate
    esac
    [ -f "$LEGACY_SQLITE" ] || return 0  # no legacy data to carry over

    echo "Found legacy SQLite DB and an external DATABASE_URI; migrating data…"
    if neezer-cli db migrate-to "$DATABASE_URI" \
        --from "sqlite:///$LEGACY_SQLITE" --skip-if-populated; then
        # A deployment that has been on the external DB for a while (many
        # boots, many upgrades) hits "already populated" every single time —
        # that still ran a full connect-and-check against $DATABASE_URI on
        # every startup for no reason, and one broken migration step (e.g. a
        # bug in a migration script) then failed the boot outright even though
        # the real database was already fine. Once the external DB is
        # confirmed populated, retire the legacy file so this never runs
        # again — rename, not delete, so the data is still there if needed.
        if [ -f "$LEGACY_SQLITE" ]; then
            mv "$LEGACY_SQLITE" "$LEGACY_SQLITE.migrated" 2>/dev/null || true
        fi
        echo "Data migration step complete."
    else
        echo "Data migration step failed; check the destination database." >&2
        return 1
    fi
}

bootstrap_admin() {
    [ -n "$NEEZER_ADMIN_USER" ] || return 0

    if [ -z "$NEEZER_ADMIN_PASSWORD" ]; then
        # No password given: mint one instead of silently doing nothing, and
        # print it once. Beats any shared default.
        NEEZER_ADMIN_PASSWORD=$(head -c 18 /dev/urandom | base64 | tr -d '/+=')
        GENERATED_PASSWORD=1
    fi

    # The documented placeholder is the password that actually ships to
    # production more often than any other, so it must never CREATE an account.
    # It is refused only when the account is about to be created: this runs on
    # every boot, and a server upgraded from before the guard (compose file or
    # .env still carrying the placeholder, real password long since changed in
    # the UI) must keep starting, not restart-loop. An existing account just
    # gets a warning. If the user list cannot be read the database has a bigger
    # problem than the password, and `user add` reports it below.
    case "$NEEZER_ADMIN_PASSWORD" in
        changeme|neezer|password|admin|123456)
            if users=$(neezer-cli user list 2>/dev/null); then
                # Rows are "<name padded to 16><*>?<TAB>…" (neezer/cli.py).
                pat=$(printf '%s' "$NEEZER_ADMIN_USER" | sed 's/[][\\.*^$/+?(){}|-]/\\&/g')
                if printf '%s\n' "$users" | sed -n '3,$p' \
                    | grep -Eq "^$pat *\*?$(printf '\t')"; then
                    echo "WARNING: NEEZER_ADMIN_PASSWORD is the placeholder password" >&2
                    echo "'$NEEZER_ADMIN_PASSWORD' (ignored: '$NEEZER_ADMIN_USER' already exists)." >&2
                    echo "Remove it from the environment." >&2
                    return 0
                fi
                echo "Refusing to create the admin account with the placeholder password" >&2
                echo "'$NEEZER_ADMIN_PASSWORD'. Set NEEZER_ADMIN_PASSWORD to a real secret." >&2
                exit 1
            fi
            echo "WARNING: could not read the user list; not creating '$NEEZER_ADMIN_USER'" >&2
            echo "with the placeholder password." >&2
            return 0
            ;;
    esac

    # `user add` initializes the DB schema and is non-interactive with
    # --password-stdin. It fails if the user already exists, which is "nothing
    # to do" — and ONLY that is silenced. Every failure used to go to
    # /dev/null, which is how a broken --password-stdin shipped: fresh
    # containers booted with no admin and nothing in the log said why.
    #
    # The password goes in on stdin: passing it as an argv element exposes it to
    # every process on the host through `ps`.
    if out=$(printf '%s' "$NEEZER_ADMIN_PASSWORD" \
        | neezer-cli user add "$NEEZER_ADMIN_USER" --password-stdin 2>&1); then
        neezer-cli user setroles "$NEEZER_ADMIN_USER" -A 2>/dev/null || true
        echo "Created admin user '$NEEZER_ADMIN_USER'."
        if [ -n "$GENERATED_PASSWORD" ]; then
            echo "Generated admin password: $NEEZER_ADMIN_PASSWORD"
            echo "Store it now — it is not printed again."
        fi
    else
        case "$out" in
            *"User '$NEEZER_ADMIN_USER' exists"*) ;;  # already there
            *)
                echo "Could not create the admin user '$NEEZER_ADMIN_USER':" >&2
                echo "$out" | tail -n 5 >&2
                ;;
        esac
    fi
}

render_config
assert_real_database

# Only touch the database when actually starting the server. Migration must run
# before bootstrap_admin: creating the admin would make the destination "non
# empty" and cause the migration to skip.
case "$1" in
    gunicorn | neezer-server | supysonic-server)
        auto_migrate
        bootstrap_admin
        ;;
esac

exec "$@"
