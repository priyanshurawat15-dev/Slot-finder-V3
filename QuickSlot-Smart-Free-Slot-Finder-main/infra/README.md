# Deployment and recovery

This configuration targets a single Linux host with Docker Compose. It is a deployment starting point, not a tested production rollout. Only the web proxy should publish a port; PostgreSQL and API stay on the private network. Enable HTTPS before using real accounts. Never seed demo accounts into a university deployment.

## Before deployment

Set a strong database password outside Git, configure the site hostname, use secure cookies, review uploaded-file storage permissions, and run migrations. Source documents are private database records; downloaded public research files are not automatically imported. Test the full backup/restore procedure on a separate database before accepting real bookings.

Copy `.env.example` to a private `.env` file (ignored by Git via `.gitignore`) and configure the production Docker Compose variables:
- `POSTGRES_PASSWORD`: strong non-empty database password (required; Compose fails if unset, and `api` production profile fails startup if `DATABASE_PASSWORD` is missing or blank).
- `SITE_ADDRESS`: approved DNS hostname with valid HTTPS/TLS (required because `COOKIE_SECURE=true` is enforced in production; plain HTTP on a non-localhost IP/domain will cause browsers to drop session cookies).

`infra/compose.yml` directly enforces `SPRING_PROFILES_ACTIVE=production`, `DEMO_SEED=false`, `COOKIE_SECURE=true`, `POSTGRES_DB=quickslot`, `POSTGRES_USER=quickslot`, `DATABASE_URL=jdbc:postgresql://database:5432/quickslot`, `DATABASE_USER=quickslot`, and `DATABASE_PASSWORD=${POSTGRES_PASSWORD}`.

Flyway migrations run automatically on API startup (`V1__core.sql` executes `CREATE EXTENSION IF NOT EXISTS btree_gist` and schema DDL), so the `quickslot` database role requires extension/schema privileges on the `quickslot` database.

Then run from the repository root:

```powershell
docker compose --env-file .env -f infra/compose.yml up --build -d
```

The API uses JDBC configuration internally. Database and API ports are not published. This command has not been executed on this host because Docker is unavailable.

## Backups

Use `infra/backup-db.sh` for automated compressed custom-format `pg_dump` backups stored outside the database container and persistent volume (default `./backups`, 14-day retention, configurable via `BACKUP_DIR` and `RETENTION_DAYS`). Retained source documents are included in the database dump. Store encrypted copies off-host and keep access restricted.

Recommended schedule for college deployment:
- **Daily** automated backup via cron (`0 2 * * * /path/to/repo/infra/backup-db.sh`) during off-peak hours.
- **Weekly** restore verification using `infra/restore-verify.sh <backup-file>` against a disposable database (`quickslot_restore_verify`, never `quickslot`).

```bash
# Create a verified timestamped backup
./infra/backup-db.sh

# Verify a backup by restoring into a separate disposable database
./infra/restore-verify.sh ./backups/quickslot_YYYYMMDDTHHMMSSZ.dump
```

For manual production recovery after confirmed data loss:
1. Stop the `api` container (`docker compose --env-file .env -f infra/compose.yml stop api`) so no writes occur during restore.
2. Restore into a newly created clean database or after explicit backup/confirmation of the target, ensuring `CREATE EXTENSION IF NOT EXISTS btree_gist;` is enabled.
3. Verify `flyway_schema_history` (`success = true`) and core table counts before starting `api`.
4. Start `api` (`docker compose --env-file .env -f infra/compose.yml start api`) and verify `GET /api/health` returns `200 OK` (`{"status":"ok","service":"quickslot-api","database":"up"}`).

## Release Checklist & Go/No-Go Criteria

### Automated Checks
1. **Configuration preflight** (does not start or modify containers):
   ```powershell
   .\infra\preflight.ps1
   ```
   Verifies `.env`, rejects placeholder/short `POSTGRES_PASSWORD`, validates `SITE_ADDRESS` (non-localhost/HTTPS), checks `DEMO_SEED`/`COOKIE_SECURE`, and runs `docker compose config --quiet`.
2. **Backend unit & PostgreSQL integration suites**:
   Run `mvn verify` with `TEST_DATABASE_URL` pointing to a disposable `quickslot_test` database and confirm 0 failures and 0 skipped tests.
3. **Pre-deployment backup & restore verification** (on the Linux Docker host):
   Run `./infra/backup-db.sh` and verify the dump with `./infra/restore-verify.sh <dump-file>` against `quickslot_restore_verify`.
4. **Post-deployment smoke test**:
   ```powershell
   .\infra\smoke-test.ps1 -BaseUrl "https://<approved-college-hostname>"
   ```
   Verifies HTTPS frontend (`/`), `/api/health` (`status=ok`, `database=up`), and `/api/rooms` (`200 OK`).

### Manual Checks
- **DNS & TLS**: Confirm the college DNS record points to the host and Caddy obtains/serves a valid HTTPS certificate (or internal college CA cert is trusted) before enabling real user logins.
- **Off-host backup**: Confirm the latest `.dump` file from `./backups` is copied to encrypted off-host storage.
- **Pilot readiness**: Confirm verified rooms, coordinator allocations, department HODs, and mapped faculty accounts are configured in `/admin`.

### Rollback Procedure & Migration Safety
- **Forward-only Flyway migrations**: `V1__core.sql`–`V12__...` do not support automatic down-migrations. Before any release containing new Flyway migrations, take a verified backup with `./infra/backup-db.sh`.
- **Rollback steps**:
  1. Stop `api` (`docker compose --env-file .env -f infra/compose.yml stop api`).
  2. If the release introduced schema/data changes that are incompatible with the previous image, restore the pre-release `.dump` into a clean database and switch `api` back to the previous image tag.
  3. Start `api` and re-run `.\infra\smoke-test.ps1`.
- **Go / No-Go Criteria for College Pilot**:
  - **GO** only when: `preflight.ps1` passes, PostgreSQL integration tests pass (0 skipped), a verified pre-release backup exists, HTTPS is active, and `smoke-test.ps1` passes.
  - **NO-GO** if any secret is default/placeholder, TLS is unavailable (`COOKIE_SECURE=true`), or `/api/health` reports `database=down`.

## Operational Checklist (College Administrators)

- **Health monitoring**: Poll `GET /api/health` (returns `200` when API + PostgreSQL are healthy, `503` when database is unreachable; exposes no secrets or internal details).
- **Log review**: Check `docker compose --env-file .env -f infra/compose.yml logs --tail=200 api web database` for `WARN`/`ERROR` entries (`production` profile logs `in.quickslot` at `INFO` and suppresses verbose web/security traces).
- **Disk & backups**: Confirm `./backups` is non-empty, outside the Docker `database` volume, and off-host copies are current.
- **Pilot readiness**: Verify rooms, coordinator allocations, department HODs, and faculty account mappings in `/admin` before opening bookings.

## Release checks

Run PostgreSQL integration tests and web build. Confirm a student cannot book, an administrator cannot approve without authority, two competing approvals cannot both succeed, and an old timetable replacement preserves other scopes. Verify secure session cookies behind the proxy and no default accounts. Exercise the import review and publication workflow using verified campus sources. Record software versions, dataset coverage and observed response times.

## Failure handling

Database outage must stop confirmations. Unverified or missing schedules remain unknown. Search results are schedule-based; users must check the physical room before entering. Never remove old occupancy simply because a timetable source is unreachable. Cache and notification failures must not silently rewrite decisions.
