# SmartRec VPS package

Target: Ubuntu 24.04 LTS, 4 vCPU, 8 GB RAM, 40 GB disk. This package is for
preparation and local configuration validation; it has not been deployed.

## Included services and resource envelope

`docker-compose.yml` runs PostgreSQL, a guarded one-shot database bootstrap,
Redis, MinIO, a bucket initializer, Backend, static Frontend, and an Nginx TLS
reverse proxy. It does not run GPU workloads. AI is disabled by default.
Normal-stack memory caps sum to about 5.9 GiB, leaving roughly 2.1 GiB for
Ubuntu, Docker, file cache, and short startup peaks; CPU limits total about
3.35 vCPU. Temporary ops-profile services can add up to 320 MiB and 0.3 vCPU.
Review actual usage before raising limits. The one-shot initializers run only
during startup. App probes check process liveness and DB/Redis/MinIO readiness;
readiness does not depend on the AI Engine.

Database, Redis AOF, MinIO objects, and Certbot webroot use persistent named
volumes. Docker log rotation is capped at five 10 MiB files per service. Redis
has a 384 MiB `noeviction` memory cap. No volume is automatically pruned.

MinIO applies browser CORS globally through `MINIO_API_CORS_ALLOW_ORIGIN`,
derived from the exact Frontend origin `https://${PUBLIC_DOMAIN}`. The bucket
initializer only creates buckets, the service account, and its scoped policy;
it does not run `mc cors set`. The MinIO health probe runs the image's bundled
`mc ready` command using an anonymous local health alias, so it does not require
`curl` or a shell in the server image.

Frontend Nginx sends `no-store` for the SPA document/fallback and one-year
immutable caching for content-hashed `/assets/`. This keeps the entry document
current after an image rebuild while allowing safe reuse of fingerprinted assets.

## Before a first deployment

1. Install a supported Docker Engine and Compose plugin on Ubuntu 24.04.
2. Point public DNS for `PUBLIC_DOMAIN` and `storage.PUBLIC_DOMAIN` to the VPS;
   open inbound TCP 80/443. Provision a VPN/private interface before changing
   `PRIVATE_BIND_ADDRESS` from its loopback default.
3. Issue a TLS certificate covering both names with Certbot HTTP-01 before
   starting the edge container. Start the temporary HTTP-only bootstrap with
   `docker compose --profile ops up -d acme-bootstrap`, run
   `docker compose --profile ops run --rm certbot-issue`, then stop the
   bootstrap. This issues for both `PUBLIC_DOMAIN` and `storage.PUBLIC_DOMAIN`
   using the shared webroot. Install and enable the supplied Certbot systemd
   timer for renewals.
   Nginx mounts `/etc/letsencrypt` read-only and redirects HTTP after issuance.
4. Copy `deploy/vps/.env.example` to `deploy/vps/.env`, generate independent
   credentials, set mode `0600`, and replace every placeholder. The renewal
   systemd unit reads this same file. Keep the MinIO console private; only its
   S3 API is published to the VPN interface. Backend uses a bucket-scoped MinIO
   account; root credentials stay in MinIO and its one-shot initializer. Set
   `GOOGLE_CLIENT_ID` to the public Client ID issued for SmartRec's OAuth app
   and registered for the Frontend origin; do not depend on a developer's
   personal OAuth app. Compose passes that one value to the Backend token
   audience and the Frontend Vite build argument. Google GIS ID-token login does
   not need a Client Secret. If the Client ID is blank, Google sign-in is
   unavailable; password sign-in remains available.
5. Review image vulnerabilities and pin image digests for the release. The
   PostgreSQL, Redis, Nginx, and Certbot tags are versioned. MinIO uses the
   repository's existing Coollabs GHCR mirror at a release tag because the
   upstream MinIO client image availability has changed; verify that mirror's
   provenance and scan its image before deployment. None of these are digest
   locks.
6. For a **new, empty staging database only**, set
   `SMARTREC_FRESH_DB_CONFIRMATION=I_UNDERSTAND_THIS_DATABASE_MUST_BE_EMPTY` in
   `.env`, then run `docker compose run --rm database-bootstrap`. This waits
   for PostgreSQL health and prints the bootstrap result. Start the remaining
   stack with `docker compose up -d` only after it succeeds; Backend also
   depends on the bootstrap service completing successfully. Clear the
   confirmation value after the first successful bootstrap.
   The script checks that the target has no user relations, applies the schema
   in one transaction, and stores a schema version plus SHA-256 marker. A repeat
   with the same package is a no-op; a changed package or non-empty unmarked DB
   fails closed. Do not set the confirmation for an existing database.
7. Compose sets Hibernate to `validate` and SQL initialization to `never`;
   Backend does not run schema updates. The bootstrap is fresh-install only.
   For an existing or unknown database, keep Backend stopped and follow the
   backup/restore and catalog review instructions below; there is no blind
   directory migration runner.

After placing the repository at `/opt/smartrec`, install monitoring with:

```sh
sudo install -m 0644 deploy/vps/systemd/*.service deploy/vps/systemd/*.timer /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now smartrec-disk-monitor.timer
```

Enable `smartrec-certbot-renew.timer` after the HTTPS certificate exists and the
edge container is running:

```sh
sudo systemctl enable --now smartrec-certbot-renew.timer
systemctl list-timers smartrec-certbot-renew.timer
```

The renewal service runs Compose with `/opt/smartrec/deploy/vps/.env`, uses the
shared Certbot webroot and certificate volume, allows up to 15 minutes for
ACME renewal, and reloads Nginx after Certbot succeeds. Read
`journalctl -u smartrec-disk-monitor.service` and
`journalctl -u smartrec-certbot-renew.service` for operator-visible results.

The Frontend API URL is `https://PUBLIC_DOMAIN/api/v1`. Nginx routes `/ws-stomp`
to the Backend SockJS endpoint and `/api/v1/ws` for the job progress socket. It
overwrites forwarded client headers, and the Backend must remain unpublished
directly so the rate limiter sees the real client through the trusted proxy.
MinIO browser upload/download URLs use `https://storage.PUBLIC_DOMAIN`; the
MinIO server allows the exact Frontend origin through its API CORS setting.
Docker DNS aliases route Backend's public MinIO client through the local TLS
edge, so it does not rely on public-IP hairpin routing.

Nginx access logs omit request paths and query strings so presigned object URLs
and their signatures are not written to logs. Do not enable default request-line
logging without reviewing that data exposure.

## Database bootstrap and upgrade policy

`database/fresh-install.sql` is the canonical empty-database bootstrap. Its
entity DDL was generated from current JPA mappings on a disposable PostgreSQL
cluster, with `object_registry` and `object_audit_log` supplied by
`src/main/resources/schema.sql` so their declared `RESTRICT`/`SET NULL` FK
actions are preserved. The bootstrap applies the ordered WP-07 schema steps and
ends with `20261215_wp07_predev_entity_first_fk_reconciliation.sql`. It skips
`20261124_meeting_audit_prompt_registry.sql` because those entity tables are in
the generated base, and skips `20261215_wp06c2_object_registry.sql` because
`schema.sql` provides those tables and indexes on this fresh-install path.
The recorded WP-07 migration manifest remains the guide for catalog-reviewed
upgrades; do not replay it blindly against an existing database.

For a database with data, do not run the fresh bootstrap. First take a custom
format backup and verify that it can be listed:

```sh
umask 077
BACKUP_FILE="/secure-backups/smartrec-$(date +%Y%m%d%H%M%S).dump"
docker compose exec -T postgres sh -ec 'pg_dump -U "$POSTGRES_USER" -d "$POSTGRES_DB" -Fc' > "$BACKUP_FILE"
pg_restore --list "$BACKUP_FILE" >/dev/null
```

Restore that backup into a separate disposable PostgreSQL database and verify
the restored schema before selecting any upgrade migrations. Inspect the target
catalog, compare constraints and migration history with
`docs/database/PRE_DEV_DATABASE_STARTUP_AND_UPGRADE_RUNBOOK.md`, then apply only
the reviewed steps. Preserve the original database and stop on duplicate or
incompatible foreign keys, unexpected data, or uncertain migration history.
Never use Hibernate `update` to upgrade a VPS database. Keep an encrypted
off-host backup and test restoration before staging acceptance.

## Capacity and monitoring

The 40 GB disk is a starting allocation, not a MinIO quota. Install the supplied
disk-monitor systemd service/timer under `/opt/smartrec/deploy/vps/systemd`; it checks the
filesystem containing Docker's data root every 15 minutes and logs a warning at
75% and critical status at 85%. Forward journald/syslog alerts to the operator's
monitoring system. Install the separate Certbot renewal service/timer too.
Track MinIO object growth and database backups separately.

When storage approaches the threshold, expand the VPS block volume/filesystem
and verify `df` before resuming writes. If adding a separate data disk, stop
stateful services, make a verified backup, move Docker's data root with ownership
and extended attributes preserved, update Docker's `data-root`, then confirm all
named volumes before restart. Never use `docker system prune --volumes` to free
SmartRec storage. Keep encrypted off-host backups and test restoration.

## Release status and blockers

- AI Semantic Mapping: **FAIL**. Keep AI disabled; do not describe it as ready.
- Fresh staging database bootstrap: **PASS** on isolated PostgreSQL 15.20 using
  the image's own `psql` client. Backend Hibernate `validate`: **PASS** on the
  resulting schema; the EntityManagerFactory initialized. This check does not
  claim a full application startup without Redis and MinIO.
- Existing-data database upgrade: **BLOCKED** pending target-specific catalog
  review and a verified backup/restore. The fresh bootstrap refuses this path.
- Actual VPS connectivity and TLS: **PENDING** DNS, VPN address, firewall,
  certificates, credentials, and image digest review.
- Deployment: **NOT PERFORMED**.
