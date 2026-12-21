#!/bin/sh
set -eu

schema_file=${SMARTREC_SCHEMA_FILE:-/schema/fresh-install.sql}
bootstrap_version=2026-12-17.1
confirmation_value=I_UNDERSTAND_THIS_DATABASE_MUST_BE_EMPTY

: "${PGHOST:?PGHOST is required}"
: "${PGDATABASE:?PGDATABASE is required}"
: "${PGUSER:?PGUSER is required}"
: "${PGPASSWORD:?PGPASSWORD is required}"

if [ ! -r "$schema_file" ]; then
    echo "Fresh schema file is missing: $schema_file" >&2
    exit 2
fi

if command -v sha256sum >/dev/null 2>&1; then
    schema_sha256=$(sha256sum "$schema_file" | awk '{print $1}')
elif command -v shasum >/dev/null 2>&1; then
    schema_sha256=$(shasum -a 256 "$schema_file" | awk '{print $1}')
else
    echo "A SHA-256 utility is required to verify the fresh schema file." >&2
    exit 2
fi

marker_exists=$(psql -X -A -t -v ON_ERROR_STOP=1 -c \
    "SELECT CASE WHEN to_regclass('public.smartrec_schema_bootstrap') IS NULL THEN 'no' ELSE 'yes' END")

if [ "$marker_exists" = yes ]; then
    applied_marker=$(psql -X -A -t -v ON_ERROR_STOP=1 -c \
        "SELECT schema_version || ':' || btrim(script_sha256) FROM public.smartrec_schema_bootstrap WHERE id = 1")
    expected_marker="$bootstrap_version:$schema_sha256"
    if [ "$applied_marker" = "$expected_marker" ]; then
        echo "Fresh schema already applied with matching checksum; no changes made."
        exit 0
    fi
    echo "Refusing bootstrap: schema marker is missing, incomplete, or belongs to another package." >&2
    exit 3
fi

if [ "${SMARTREC_FRESH_DB_CONFIRMATION:-}" != "$confirmation_value" ]; then
    echo "Refusing first-time bootstrap: set SMARTREC_FRESH_DB_CONFIRMATION only after confirming this is a new empty staging database." >&2
    exit 4
fi

existing_objects=$(psql -X -A -t -v ON_ERROR_STOP=1 -c "
    SELECT
        (SELECT count(*)
         FROM pg_namespace n
         WHERE n.nspname NOT IN ('pg_catalog', 'information_schema', 'public')
           AND n.nspname !~ '^pg_toast')
      + (SELECT count(*)
         FROM pg_class c
         JOIN pg_namespace n ON n.oid = c.relnamespace
         WHERE n.nspname = 'public')
      + (SELECT count(*)
         FROM pg_proc p
         JOIN pg_namespace n ON n.oid = p.pronamespace
         WHERE n.nspname = 'public')
      + (SELECT count(*)
         FROM pg_type t
         JOIN pg_namespace n ON n.oid = t.typnamespace
         WHERE n.nspname = 'public'
           AND t.typtype IN ('b', 'c', 'd', 'e', 'm', 'r'))
")

if [ "$existing_objects" -ne 0 ]; then
    echo "Refusing fresh bootstrap: target contains $existing_objects user objects. Existing databases require the reviewed upgrade runbook." >&2
    exit 5
fi

psql -X -v ON_ERROR_STOP=1 \
    -v bootstrap_version="$bootstrap_version" \
    -v bootstrap_sha256="$schema_sha256" \
    -f "$schema_file"

applied_marker=$(psql -X -A -t -v ON_ERROR_STOP=1 -c \
    "SELECT schema_version || ':' || btrim(script_sha256) FROM public.smartrec_schema_bootstrap WHERE id = 1")
if [ "$applied_marker" != "$bootstrap_version:$schema_sha256" ]; then
    echo "Fresh schema transaction completed without the expected marker; stop before Backend startup." >&2
    exit 6
fi

echo "Fresh schema applied and checksum verified."
