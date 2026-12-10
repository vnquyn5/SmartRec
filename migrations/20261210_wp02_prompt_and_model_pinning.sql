BEGIN;

-- Extend the existing prompt source of truth. Existing rows remain drafts until
-- an authorized release explicitly publishes them.
ALTER TABLE prompt_registry
    ADD COLUMN IF NOT EXISTS variables_json TEXT NOT NULL DEFAULT '{}',
    ADD COLUMN IF NOT EXISTS output_schema_version VARCHAR(120) NOT NULL
        DEFAULT 'smartrec.ai.meeting-summary.v1',
    ADD COLUMN IF NOT EXISTS lifecycle_status VARCHAR(16) NOT NULL DEFAULT 'DRAFT',
    ADD COLUMN IF NOT EXISTS is_active BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS published_at TIMESTAMP WITH TIME ZONE;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'ck_prompt_registry_lifecycle_status'
          AND conrelid = 'prompt_registry'::regclass
    ) THEN
        ALTER TABLE prompt_registry
            ADD CONSTRAINT ck_prompt_registry_lifecycle_status
                CHECK (lifecycle_status IN ('DRAFT', 'PUBLISHED'));
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'ck_prompt_registry_active_is_published'
          AND conrelid = 'prompt_registry'::regclass
    ) THEN
        ALTER TABLE prompt_registry
            ADD CONSTRAINT ck_prompt_registry_active_is_published
                CHECK (NOT is_active OR lifecycle_status = 'PUBLISHED');
    END IF;
END;
$$;

CREATE UNIQUE INDEX IF NOT EXISTS uq_prompt_registry_active_identifier
    ON prompt_registry (prompt_identifier)
    WHERE is_active = TRUE;

CREATE OR REPLACE FUNCTION prevent_published_prompt_content_change()
RETURNS TRIGGER AS $$
BEGIN
    IF OLD.lifecycle_status = 'PUBLISHED'
       AND (NEW.lifecycle_status IS DISTINCT FROM OLD.lifecycle_status
         OR NEW.created_at IS DISTINCT FROM OLD.created_at
         OR NEW.published_at IS DISTINCT FROM OLD.published_at
         OR NEW.prompt_identifier IS DISTINCT FROM OLD.prompt_identifier
         OR NEW.prompt_version IS DISTINCT FROM OLD.prompt_version
         OR NEW.prompt_content IS DISTINCT FROM OLD.prompt_content
         OR NEW.variables_json IS DISTINCT FROM OLD.variables_json
         OR NEW.output_schema_version IS DISTINCT FROM OLD.output_schema_version) THEN
        RAISE EXCEPTION 'published prompt versions are immutable';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_prompt_registry_immutable_published
    ON prompt_registry;
CREATE TRIGGER trg_prompt_registry_immutable_published
    BEFORE UPDATE ON prompt_registry
    FOR EACH ROW EXECUTE FUNCTION prevent_published_prompt_content_change();

-- Pin the inference contract on the processing job. These are nullable so
-- previously created jobs remain readable and retain their legacy behavior.
ALTER TABLE processing_jobs
    ADD COLUMN IF NOT EXISTS ai_prompt_version VARCHAR(120),
    ADD COLUMN IF NOT EXISTS ai_model_config_version VARCHAR(100),
    ADD COLUMN IF NOT EXISTS ai_model_identifier VARCHAR(255);

-- Additive usage metadata. Existing owner/workspace and idempotency indexes
-- are untouched.
ALTER TABLE ai_usage
    ADD COLUMN IF NOT EXISTS prompt_version VARCHAR(120),
    ADD COLUMN IF NOT EXISTS model_config_version VARCHAR(100);

COMMIT;
