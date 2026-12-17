# SmartRec VPS package

Target: Ubuntu 24.04 LTS, 4 vCPU, 8 GB RAM, 40 GB disk. This package is for
preparation and local configuration validation; it has not been deployed.

## Included services and resource envelope

`docker-compose.yml` runs PostgreSQL, Redis, MinIO, a one-shot bucket/CORS
initializer, Backend, static Frontend, and an Nginx TLS reverse proxy. It does
not run GPU workloads. AI is disabled by default. The Compose memory limits sum
to about 5.75 GiB, leaving roughly 2.25 GiB for Ubuntu, Docker, file cache, and
short startup peaks; CPU limits total about 3.25 vCPU, leaving capacity for the
host. The MinIO initializer runs only during startup. Review actual usage before
raising limits. App probes check process liveness and DB/Redis/MinIO readiness;
readiness does not depend on the AI Engine.

Database, Redis AOF, MinIO objects, and Certbot webroot use persistent named
volumes. Docker log rotation is capped at five 10 MiB files per service. Redis
has a 384 MiB `noeviction` memory cap. No volume is automatically pruned.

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
4. Copy `.env.example` to `.env`, generate independent credentials, set mode
   `0600`, and replace every placeholder. Keep the MinIO console private; only
   its S3 API is published to the VPN interface. Backend uses a bucket-scoped
   MinIO account; root credentials stay in MinIO and its one-shot initializer.
5. Review image vulnerabilities and pin image digests for the release. The
   PostgreSQL, Redis, Nginx, and Certbot tags are versioned. MinIO uses the
   repository's existing Coollabs GHCR mirror at a release tag because the
   upstream MinIO client image availability has changed; verify that mirror's
   provenance and scan its image before deployment. None of these are digest
   locks.
6. Review the database migration plan before startup. Compose sets Hibernate to
   `validate` and SQL initialization to `never`; it does not run migrations.
   The repository currently has SQL files in more than one location and no
   configured migration runner. Do not use `ddl-auto=update` for production.
7. Review backup/restore and retention policy, then validate the filled config.
   The operator must explicitly start services after all blockers are closed.

After placing the repository at `/opt/smartrec`, install monitoring with:

```sh
sudo install -m 0644 deploy/vps/systemd/*.service deploy/vps/systemd/*.timer /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now smartrec-disk-monitor.timer
```

Enable `smartrec-certbot-renew.timer` after the HTTPS certificate exists and the
edge container is running. The provided service renews with the shared webroot,
then reloads Nginx. Read `journalctl -u smartrec-disk-monitor.service` and
`journalctl -u smartrec-certbot-renew.service` for operator-visible results.

The Frontend API URL is `https://PUBLIC_DOMAIN/api/v1`. Nginx routes `/ws-stomp`
to the Backend SockJS endpoint and `/api/v1/ws` for the job progress socket. It
overwrites forwarded client headers, and the Backend must remain unpublished
directly so the rate limiter sees the real client through the trusted proxy.
MinIO browser upload/download URLs use `https://storage.PUBLIC_DOMAIN`; the
initialization job applies exact-origin CORS to both buckets.
Docker DNS aliases route Backend's public MinIO client through the local TLS
edge, so it does not rely on public-IP hairpin routing.

Nginx access logs omit request paths and query strings so presigned object URLs
and their signatures are not written to logs. Do not enable default request-line
logging without reviewing that data exposure.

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
- Production database startup: **BLOCKED** until the canonical ordered migration
  set, backup, and restore plan are reviewed. This package deliberately disables
  schema mutation at application startup.
- Actual VPS connectivity and TLS: **PENDING** DNS, VPN address, firewall,
  certificates, credentials, and image digest review.
- Deployment: **NOT PERFORMED**.
