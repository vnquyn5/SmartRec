-- Keep the database enum check in sync with JobStatus. Hibernate's update mode
-- does not replace an already-created enum check constraint when enum values change.
-- Keep replacement of both checks atomic so a failed validation cannot leave
-- an existing table without its prior status guard.
BEGIN;
ALTER TABLE processing_jobs
    DROP CONSTRAINT IF EXISTS processing_jobs_status_check;

ALTER TABLE processing_jobs
    ADD CONSTRAINT processing_jobs_status_check
    CHECK (status IN (
        'PENDING',
        'QUEUED',
        'RUNNING',
        'PROCESSING',
        'RETRYING',
        'PAUSE_REQUESTED',
        'PAUSED',
        'CANCEL_REQUESTED',
        'CANCELLED',
        'COMPLETED',
        'FAILED',
        'DLQ'
    ));

ALTER TABLE job_stages
    DROP CONSTRAINT IF EXISTS job_stages_status_check;

ALTER TABLE job_stages
    ADD CONSTRAINT job_stages_status_check
    CHECK (status IN ('PENDING', 'PROCESSING', 'RETRYING', 'PAUSED', 'CANCELLED', 'SUCCESS', 'FAILED', 'SKIPPED'));
COMMIT;

ALTER TABLE processing_jobs ADD COLUMN IF NOT EXISTS last_heartbeat_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE processing_jobs ADD COLUMN IF NOT EXISTS execution_id UUID;
ALTER TABLE processing_jobs ADD COLUMN IF NOT EXISTS lease_expires_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE processing_jobs ADD COLUMN IF NOT EXISTS pause_requested_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE processing_jobs ADD COLUMN IF NOT EXISTS cancel_requested_at TIMESTAMP WITH TIME ZONE;

-- A callback updates the pre-created row for its job/stage pair. This database
-- guard also prevents duplicate rows if concurrent job setup paths ever race.
CREATE UNIQUE INDEX IF NOT EXISTS uq_job_stages_job_id_stage
    ON job_stages (job_id, stage);

CREATE UNIQUE INDEX IF NOT EXISTS uq_ai_usage_request_id_not_null
    ON ai_usage (request_id)
    WHERE request_id IS NOT NULL;

CREATE TABLE IF NOT EXISTS job_dispatch_outbox (
    id UUID PRIMARY KEY,
    job_id UUID NOT NULL REFERENCES processing_jobs(id) ON DELETE CASCADE,
    attempt_count INTEGER NOT NULL DEFAULT 0,
    available_at TIMESTAMP WITH TIME ZONE NOT NULL,
    dispatched_at TIMESTAMP WITH TIME ZONE,
    last_error VARCHAR(1000),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_job_dispatch_outbox_pending
    ON job_dispatch_outbox (available_at, created_at) WHERE dispatched_at IS NULL;

-- Cross-speaker Whisper segments keep their source text/timing but have no
-- single defensible speaker identity. Persist that state without inventing a
-- synthetic speaker row; existing transcript rows remain ATTRIBUTED.
ALTER TABLE transcripts ALTER COLUMN speaker_id DROP NOT NULL;
ALTER TABLE transcripts ADD COLUMN IF NOT EXISTS attribution_status VARCHAR(40) NOT NULL DEFAULT 'ATTRIBUTED';

-- Shared AI artifact metadata. This registry does not perform physical deletion.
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
    CONSTRAINT uq_object_registry_bucket_key UNIQUE (bucket, object_key),
    CONSTRAINT ck_object_registry_state CHECK (
        state IN ('PENDING', 'UPLOADING', 'READY', 'MARKED_FOR_DELETION', 'DELETED')
    ),
    CONSTRAINT ck_object_registry_ready_integrity CHECK (
        state <> 'READY' OR (size_bytes IS NOT NULL AND size_bytes >= 0
            AND checksum ~ '^[0-9a-f]{64}$')
    )
);
ALTER TABLE object_registry ADD COLUMN IF NOT EXISTS artifact_intent_key VARCHAR(96);
CREATE UNIQUE INDEX IF NOT EXISTS uq_object_registry_artifact_intent_key
    ON object_registry (artifact_intent_key) WHERE artifact_intent_key IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_object_registry_owner_state ON object_registry (owner_id, state);
CREATE INDEX IF NOT EXISTS idx_object_registry_meeting_job ON object_registry (meeting_id, job_id);
CREATE INDEX IF NOT EXISTS idx_object_registry_parent ON object_registry (parent_object_id);
CREATE INDEX IF NOT EXISTS idx_object_registry_pending_stale
    ON object_registry (created_at) WHERE state = 'PENDING';
CREATE INDEX IF NOT EXISTS idx_object_registry_marked_for_deletion
    ON object_registry (updated_at) WHERE state = 'MARKED_FOR_DELETION';

-- Keep lifecycle audit when a registry row is retained; this package never purges it.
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
CREATE INDEX IF NOT EXISTS idx_object_audit_log_object_id
    ON object_audit_log (object_id, created_at DESC);
