BEGIN;

ALTER TABLE media_file ADD COLUMN IF NOT EXISTS storage_location varchar(64);
ALTER TABLE media_file ADD COLUMN IF NOT EXISTS row_version bigint NOT NULL DEFAULT 0;
CREATE INDEX IF NOT EXISTS idx_media_file_workspace_id ON media_file (workspace_id, id);

CREATE TABLE IF NOT EXISTS media_migration_runs (
    id uuid PRIMARY KEY,
    version bigint NOT NULL,
    workspace_id uuid NOT NULL,
    scope_digest varchar(64) NOT NULL,
    source_provider varchar(255) NOT NULL,
    source_bucket varchar(255) NOT NULL,
    target_alias varchar(64) NOT NULL,
    target_provider varchar(255) NOT NULL,
    target_bucket varchar(255) NOT NULL,
    started_at timestamptz NOT NULL,
    inventory_complete boolean NOT NULL,
    rollback_requested boolean NOT NULL
);

CREATE TABLE IF NOT EXISTS media_migration_entries (
    id uuid PRIMARY KEY,
    version bigint NOT NULL,
    run_id uuid NOT NULL REFERENCES media_migration_runs(id),
    media_id uuid NOT NULL,
    object_key varchar(1000),
    expected_size bigint,
    expected_mime varchar(255),
    expected_sha256 varchar(64),
    uploader uuid,
    media_created_at timestamptz,
    media_version bigint,
    activated_version bigint,
    source_sha256 varchar(64),
    target_revision text,
    error_code varchar(64),
    retry_count integer NOT NULL,
    checksum_mismatch boolean NOT NULL,
    state varchar(32) NOT NULL,
    retry_state varchar(32),
    CONSTRAINT uq_media_migration_run_media UNIQUE (run_id, media_id)
);

CREATE INDEX IF NOT EXISTS idx_media_migration_run_id ON media_migration_entries (run_id, id);

COMMIT;
