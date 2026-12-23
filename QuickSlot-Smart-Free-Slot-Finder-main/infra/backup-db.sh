#!/usr/bin/env bash
set -euo pipefail

# QuickSlot PostgreSQL backup script for Docker Compose deployments.
# Stores compressed custom-format dumps outside the database container/volume.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

COMPOSE_FILE="${COMPOSE_FILE:-$REPO_ROOT/infra/compose.yml}"
ENV_FILE="${ENV_FILE:-$REPO_ROOT/.env}"
BACKUP_DIR="${BACKUP_DIR:-$REPO_ROOT/backups}"
RETENTION_DAYS="${RETENTION_DAYS:-14}"
POSTGRES_USER="${POSTGRES_USER:-quickslot}"
POSTGRES_DB="${POSTGRES_DB:-quickslot}"

if ! [[ "$RETENTION_DAYS" =~ ^[0-9]+$ ]] || [ "$RETENTION_DAYS" -lt 1 ]; then
  echo "ERROR: RETENTION_DAYS must be a positive integer." >&2
  exit 1
fi

if [ -z "$POSTGRES_USER" ] || [ -z "$POSTGRES_DB" ]; then
  echo "ERROR: POSTGRES_USER and POSTGRES_DB must be non-empty." >&2
  exit 1
fi

if [ ! -f "$ENV_FILE" ]; then
  echo "ERROR: Env file not found at $ENV_FILE" >&2
  exit 1
fi

mkdir -p "$BACKUP_DIR"

TIMESTAMP="$(date -u +%Y%m%dT%H%M%SZ)"
BACKUP_FILE="$BACKUP_DIR/quickslot_${TIMESTAMP}.dump"
TMP_FILE="${BACKUP_FILE}.tmp"

cleanup() {
  rm -f "$TMP_FILE"
}
trap cleanup EXIT

echo "Starting PostgreSQL backup to $BACKUP_FILE ..."
docker compose --env-file "$ENV_FILE" -f "$COMPOSE_FILE" exec -T database \
  pg_dump -U "$POSTGRES_USER" -d "$POSTGRES_DB" --format=custom --compress=6 > "$TMP_FILE"

if [ ! -s "$TMP_FILE" ]; then
  echo "ERROR: Backup file is empty; aborting." >&2
  exit 1
fi

# Verify archive readability via pg_restore --list inside the database container
docker compose --env-file "$ENV_FILE" -f "$COMPOSE_FILE" exec -T database \
  pg_restore --list < "$TMP_FILE" > /dev/null

mv "$TMP_FILE" "$BACKUP_FILE"
chmod 600 "$BACKUP_FILE" || true

# Prune old backups only after a verified backup succeeds
find "$BACKUP_DIR" -maxdepth 1 -type f -name 'quickslot_*.dump' -mtime +"$RETENTION_DAYS" -delete

echo "Backup completed and verified: $BACKUP_FILE"
