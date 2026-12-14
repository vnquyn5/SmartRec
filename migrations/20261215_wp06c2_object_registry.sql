BEGIN;

-- Additive reuse of the SCRUM-396 candidate registry. Existing object keys remain
-- unique; artifact_intent_key adds retry-safe logical identity for the AI adapter.
CREATE TABLE IF NOT EXISTS object_registry (
    id UUID PRIMARY KEY,
    bucket VARCHAR(100) NOT NULL,
    object_key VARCHAR(1000) NOT NULL,
    size_bytes BIGINT,
    checksum VARCHAR(128),
    mime_type VARCHAR(100),
    artifact_type VARCHAR(50) NOT NULL,
    state VARCHAR(30) NOT NULL,
    owner_id UUID NOT NULL REFERENCES users(id) ON DELETE RESTRICT,
    meeting_id UUID REFERENCES meetings(id) ON DELETE RESTRICT,
    job_id UUID REFERENCES processing_jobs(id) ON DELETE RESTRICT,
    parent_object_id UUID REFERENCES object_registry(id) ON DELETE RESTRICT,
    artifact_intent_key VARCHAR(96),
    metadata JSONB,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMP WITH TIME ZONE,
    CONSTRAINT uq_object_registry_bucket_key UNIQUE (bucket, object_key)
);

-- Compatibility with the previously proposed candidate table: add only the
-- idempotency field and protection constraints; do not rewrite historical SQL.
ALTER TABLE object_registry
    ADD COLUMN IF NOT EXISTS artifact_intent_key VARCHAR(96);

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'ck_object_registry_state'
                   AND conrelid = 'object_registry'::regclass) THEN
        ALTER TABLE object_registry ADD CONSTRAINT ck_object_registry_state
            CHECK (state IN ('PENDING', 'UPLOADING', 'READY', 'MARKED_FOR_DELETION', 'DELETED')) NOT VALID;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'ck_object_registry_ready_integrity'
                   AND conrelid = 'object_registry'::regclass) THEN
        ALTER TABLE object_registry ADD CONSTRAINT ck_object_registry_ready_integrity
            CHECK (state <> 'READY' OR (size_bytes IS NOT NULL AND size_bytes >= 0
                AND checksum ~ '^[0-9a-f]{64}$')) NOT VALID;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'fk_object_registry_meeting_restrict'
                   AND conrelid = 'object_registry'::regclass) THEN
        ALTER TABLE object_registry ADD CONSTRAINT fk_object_registry_meeting_restrict
            FOREIGN KEY (meeting_id) REFERENCES meetings(id) ON DELETE RESTRICT NOT VALID;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'fk_object_registry_job_restrict'
                   AND conrelid = 'object_registry'::regclass) THEN
        ALTER TABLE object_registry ADD CONSTRAINT fk_object_registry_job_restrict
            FOREIGN KEY (job_id) REFERENCES processing_jobs(id) ON DELETE RESTRICT NOT VALID;
    END IF;
END;
$$;

CREATE UNIQUE INDEX IF NOT EXISTS uq_object_registry_bucket_key
    ON object_registry (bucket, object_key);
CREATE UNIQUE INDEX IF NOT EXISTS uq_object_registry_artifact_intent_key
    ON object_registry (artifact_intent_key) WHERE artifact_intent_key IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_object_registry_owner_state ON object_registry (owner_id, state);
CREATE INDEX IF NOT EXISTS idx_object_registry_meeting_job ON object_registry (meeting_id, job_id);
CREATE INDEX IF NOT EXISTS idx_object_registry_parent ON object_registry (parent_object_id);
CREATE INDEX IF NOT EXISTS idx_object_registry_pending_stale
    ON object_registry (created_at) WHERE state = 'PENDING';
CREATE INDEX IF NOT EXISTS idx_object_registry_marked_for_deletion
    ON object_registry (updated_at) WHERE state = 'MARKED_FOR_DELETION';

CREATE TABLE IF NOT EXISTS object_audit_log (
    id UUID PRIMARY KEY,
    object_id UUID NOT NULL REFERENCES object_registry(id) ON DELETE RESTRICT,
    from_state VARCHAR(30),
    to_state VARCHAR(30) NOT NULL,
    performed_by UUID REFERENCES users(id) ON DELETE SET NULL,
    reason VARCHAR(500),
    context_metadata JSONB,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'fk_object_audit_log_object_restrict'
                   AND conrelid = 'object_audit_log'::regclass) THEN
        ALTER TABLE object_audit_log ADD CONSTRAINT fk_object_audit_log_object_restrict
            FOREIGN KEY (object_id) REFERENCES object_registry(id) ON DELETE RESTRICT NOT VALID;
    END IF;
END;
$$;

CREATE INDEX IF NOT EXISTS idx_object_audit_log_object_id
    ON object_audit_log (object_id, created_at DESC);

COMMIT;
