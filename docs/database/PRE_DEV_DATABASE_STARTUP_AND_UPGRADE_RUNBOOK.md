# Pre-Dev Database Startup and Upgrade Runbook

## Purpose

Use this runbook before starting Backend against an existing or unknown database.
It distinguishes the historical WP-07 isolated migration verification from the
fresh-only VPS bootstrap now provided under `deploy/vps/database/`.

Local application defaults remain mutation-capable: Hibernate uses
`ddl-auto=update`, and the `dev` profile uses SQL initialization. Do not start
that profile against an unknown database as an inspection method. VPS Compose
overrides this with `ddl-auto=validate` and `spring.sql.init.mode=never`.

## VPS fresh database

Use `deploy/vps/scripts/bootstrap-fresh-database.sh` through the
`database-bootstrap` Compose service. It refuses a non-empty unmarked database,
requires an explicit fresh-database confirmation on first use, applies the
checked-in canonical SQL in one transaction, and records its version/checksum.
An exact repeat is a no-op. Backend startup depends on successful completion and
uses Hibernate `validate`; it never runs Hibernate `update` or Spring SQL init.

The canonical fresh path starts from current JPA entity DDL, applies the ordered
schema changes listed in `deploy/vps/database/fresh-install.sql`, creates the
Object Registry tables from `src/main/resources/schema.sql`, then runs the
WP-07 FK reconciliation. It skips `20261124_meeting_audit_prompt_registry.sql`
because those entity tables are in the generated base, and skips
`20261215_wp06c2_object_registry.sql` because `schema.sql` creates those tables
and indexes with the required FK actions. The checksum marker prevents silently
applying a different bootstrap to an initialized database.

## Historical WP-07 isolated migration verification

WP-07 recorded entity-first schema initialization, `schema.sql`, and
catalog-selected migrations on isolated PostgreSQL 17.12 fresh and synthetic
legacy databases. That verification supports the migration manifest below; it
is not the VPS bootstrap procedure and does not authorize replay against a real
database. VPS bootstrap uses static DDL and does not run Hibernate `update`.

## Existing or unknown database

1. Keep the Backend stopped. Record the endpoint and database identity without exposing credentials. Do not read application data to establish schema compatibility.
2. Run read-only catalog inspection for tables, columns, constraints, indexes, and migration artifacts. Compare the result with the expected entity-first schema and the manifest below.
3. Take a restorable backup and verify restore into a separate isolated database before any mutation. Confirm ownership and obtain approval for the target database.
4. Select migrations from observed schema state and their prerequisites, not from filename order or assumed migration history. If a prerequisite is absent, a constraint differs, or a uniqueness check would fail, stop and resolve the discrepancy before startup.
5. Do not start the application with `dev` configuration until the schema has been reviewed and the selected migration steps are approved. Local `ddl-auto=update` and `spring.sql.init.mode=always` settings can mutate schema on startup. VPS Compose must remain on `validate`/`never`.
6. After the approved changes, validate constraints and indexes, verify preserved row counts/checksums for an agreed synthetic or otherwise authorized sample, and test restore/rollback procedure before application startup.

This runbook does not authorize an upgrade of a Backend member database. The isolated legacy fixture used for verification was synthetic and does not establish the history of any real database.

## WP-07 catalog-selected migration manifest (historical)

This records the order verified in the earlier Hibernate-first isolated runs.
For an existing database, apply only after checking each prerequisite against
the target catalog. These outcomes do not prove that every existing database is
compatible and are not the fresh VPS bootstrap order above.

| Order | Migration | Prerequisite / already-satisfied check | Verified outcome |
| --- | --- | --- | --- |
| 1 | `20261008_job_execution_lease.sql` | Inspect job lease columns, outbox table, and indexes. | Verified; existing Hibernate-created structures made portions no-op. |
| 2 | `20261028_meeting_folders.sql` | Check folders and meeting folder reference. | Applied/verified. |
| 3 | `20261028_folder_hierarchy.sql` | Inspect folder owner and parent constraints/indexes; do not infer a one-column FK from a composite FK. | Applied/verified; exact single-column reconciliation preserves the composite parent FK. |
| 4 | `20261028_pending_media_uploads.sql` | Check pending upload table and indexes. | Applied/verified. |
| 5 | `20261105_action_item_llm_metadata.sql` | Check metadata columns and existing values. | Applied/verified; synthetic fixture update affected zero rows. |
| 6 | `20261106_speaker_identity_sync.sql` | Check speaker identity columns/indexes. | Applied/verified. |
| 7 | `20261113_public_share_links.sql` | Check share and audit tables, FK actions, and status constraints. | Applied/verified. |
| 8 | `20261117_transcripts_fts_index.sql` | Inspect the transcript FTS index and its expression first. | Applied/verified after catalog-based text-search configuration lookup; do not create a duplicate index. |
| 9 | `20261118_processing_job_event_sequence.sql` | Check event sequence column and index. | Applied/verified. |
| 10 | `20261125_meeting_audit_review_values.sql` | Check review audit columns and check constraints. | Applied/verified. |
| 11 | `20261125_review_audit_job_id.sql` | Check audit `job_id` column and FK. | Applied/verified. |
| 12 | `20261210_wp02_prompt_and_model_pinning.sql` | Inspect prompt registry and job pin columns/indexes. | Applied/verified; Hibernate-satisfied structures were not duplicated. |
| 13 | `20261215_wp06c2_object_registry.sql` | Inspect object registry/audit tables, keys, checks, and FK actions. | Applied/verified. |
| 14 | `20261215_wp07_predev_entity_first_fk_reconciliation.sql` | Inspect exact child-column FKs and referenced owner/meeting/job columns. | Applied/verified; composite folder parent FK remains separate from the owner FK. |

The manifest is a review aid, not an automatic migration runner. Some files are state-dependent and not universally idempotent; classify each as applicable, already satisfied, or blocked from the actual catalog before execution.

## Exclusions and stop conditions

- Do not apply `20261124_meeting_audit_prompt_registry.sql` to a Hibernate-first schema when its tables already exist; it uses unconditional table creation.
- Do not apply V3/V4 candidates or `20261031` Object Registry candidate migrations alongside the canonical Object Registry migration.
- Do not apply multiple competing transcript FTS definitions.
- Stop on any incompatible constraint, unexpected duplicate/orphan data, failed validation, or uncertain target identity. Do not drop or rewire constraints to force a migration through.
- Keep a written record of migration history uncertainty. Catalog state can establish current structure, but cannot prove which historical migration path produced it.
