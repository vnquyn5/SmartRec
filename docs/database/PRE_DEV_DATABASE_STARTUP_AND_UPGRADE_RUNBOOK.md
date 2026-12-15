# Pre-Dev Database Startup and Upgrade Runbook

## Purpose

Use this checklist before starting the Backend against a database that may already contain data. It records the isolated verification order and guards against an automatic upgrade of an unknown database.

The current application configuration is mutation-capable: Hibernate uses `ddl-auto=update`, and the `dev` profile uses SQL initialization. Starting the application can therefore change schema state. Do not start it against an unknown existing database as an inspection method.

## Fresh isolated database

1. Create a dedicated PostgreSQL instance/database and test-only credentials. Do not reuse an application volume or development/production credentials.
2. Set `SPRING_PROFILES_ACTIVE=dev` explicitly. Set `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, and `SPRING_DATASOURCE_PASSWORD` to the verified isolated target. Confirm the URL resolves to the expected loopback host, port, and database before startup.
3. Confirm the target has no application tables. Start the Backend only after that check. The verified order is Hibernate schema update, followed by the `schema.sql` initializer.
4. Apply only the migration entries below whose prerequisites are satisfied. Stop on any SQL error or unexpected catalog state; do not use a blind directory runner.
5. Verify tables, columns, constraint definitions and validation state, FK delete behavior, and index predicates. Restart against the same isolated database and repeat the catalog spot checks.

## Existing or unknown database

1. Keep the Backend stopped. Record the endpoint and database identity without exposing credentials. Do not read application data to establish schema compatibility.
2. Run read-only catalog inspection for tables, columns, constraints, indexes, and migration artifacts. Compare the result with the expected entity-first schema and the manifest below.
3. Take a restorable backup and verify restore into a separate isolated database before any mutation. Confirm ownership and obtain approval for the target database.
4. Select migrations from observed schema state and their prerequisites, not from filename order or assumed migration history. If a prerequisite is absent, a constraint differs, or a uniqueness check would fail, stop and resolve the discrepancy before startup.
5. Do not start the application with `dev` configuration until the schema has been reviewed and the selected migration steps are approved. The current `ddl-auto=update` and `spring.sql.init.mode=always` settings can mutate schema on startup.
6. After the approved changes, validate constraints and indexes, verify preserved row counts/checksums for an agreed synthetic or otherwise authorized sample, and test restore/rollback procedure before application startup.

This runbook does not authorize an upgrade of a Backend member database. The isolated legacy fixture used for verification was synthetic and does not establish the history of any real database.

## Canonical isolated verification manifest

Apply in this order, only after checking the listed prerequisite against the target catalog. The outcomes below describe the isolated PostgreSQL 17.12 fresh and synthetic-legacy runs; they are not proof that every existing database is compatible.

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
