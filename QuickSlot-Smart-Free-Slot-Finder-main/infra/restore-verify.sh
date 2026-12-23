#!/usr/bin/env bash
set -euo pipefail

# QuickSlot PostgreSQL restore verification script.
# Restores a custom-format dump into a SEPARATE disposable database and verifies
# Flyway migration history and core table readability.
# NEVER targets the live production 'quickslot' database.

if [ $# -lt 1 ]; then
  echo "Usage: $0 <backup-dump-file> [disposable-target-db]" >&2
  exit 1
fi

BACKUP_FILE="$1"
TARGET_DB="${2:-quickslot_restore_verify}"

if [ ! -s "$BACKUP_FILE" ]; then
  echo "ERROR: Backup file does not exist or is empty: $BACKUP_FILE" >&2
  exit 1
fi

TARGET_DB_LOWER="$(printf '%s' "$TARGET_DB" | tr '[:upper:]' '[:lower:]')"
case "$TARGET_DB_LOWER" in
  quickslot|postgres|template0|template1)
    echo "ERROR: Refusing to overwrite protected database '$TARGET_DB'. Use a disposable target DB." >&2
    exit 1
    ;;
esac

if ! [[ "$TARGET_DB" =~ ^[a-zA-Z0-9_]+$ ]]; then
  echo "ERROR: Invalid target database name: $TARGET_DB" >&2
  exit 1
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
COMPOSE_FILE="${COMPOSE_FILE:-$REPO_ROOT/infra/compose.yml}"
ENV_FILE="${ENV_FILE:-$REPO_ROOT/.env}"
POSTGRES_USER="${POSTGRES_USER:-quickslot}"

if [ ! -f "$ENV_FILE" ]; then
  echo "ERROR: Env file not found at $ENV_FILE" >&2
  exit 1
fi

echo "Recreating disposable verification database '$TARGET_DB' ..."
docker compose --env-file "$ENV_FILE" -f "$COMPOSE_FILE" exec -T database \
  psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d postgres \
  -c "DROP DATABASE IF EXISTS \"$TARGET_DB\";" \
  -c "CREATE DATABASE \"$TARGET_DB\" OWNER \"$POSTGRES_USER\";"

docker compose --env-file "$ENV_FILE" -f "$COMPOSE_FILE" exec -T database \
  psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$TARGET_DB" \
  -c "CREATE EXTENSION IF NOT EXISTS btree_gist;"

echo "Restoring '$BACKUP_FILE' into '$TARGET_DB' ..."
docker compose --env-file "$ENV_FILE" -f "$COMPOSE_FILE" exec -T database \
  pg_restore --exit-on-error --no-owner -U "$POSTGRES_USER" -d "$TARGET_DB" < "$BACKUP_FILE"

echo "Verifying Flyway history and core tables in '$TARGET_DB' ..."
docker compose --env-file "$ENV_FILE" -f "$COMPOSE_FILE" exec -T database \
  psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$TARGET_DB" \
  -c "DO \$\$ BEGIN IF (SELECT count(*) FROM flyway_schema_history WHERE success = true) = 0 THEN RAISE EXCEPTION 'No successful Flyway migrations found'; END IF; IF (SELECT count(*) FROM flyway_schema_history WHERE success = false) > 0 THEN RAISE EXCEPTION 'Failed Flyway migrations found'; END IF; END \$\$;" \
  -c "SELECT (SELECT count(*) FROM users) AS users, (SELECT count(*) FROM rooms) AS rooms, (SELECT count(*) FROM booking_requests) AS booking_requests, (SELECT count(*) FROM timetable_revisions) AS timetable_revisions;"

echo "Restore verification succeeded against disposable database '$TARGET_DB'."
