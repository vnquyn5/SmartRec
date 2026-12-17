-- SmartRec VPS fresh PostgreSQL schema. Fresh-install only; run through the guarded bootstrap script.

-- Entity DDL was generated from current JPA mappings on an isolated PostgreSQL 18.6 database.

-- object_registry/object_audit_log are intentionally created below by schema.sql, whose FK actions

-- are the canonical RESTRICT/SET NULL contract checked by the final WP-07 reconciliation.

BEGIN;

--
-- PostgreSQL database dump
--


-- Dumped from database version 18.6 (Homebrew)
-- Dumped by pg_dump version 18.6 (Homebrew)

SET statement_timeout = 0;
SET lock_timeout = 0;
SET idle_in_transaction_session_timeout = 0;
SET client_encoding = 'UTF8';
SET standard_conforming_strings = on;
SELECT pg_catalog.set_config('search_path', '', false);
SET check_function_bodies = false;
SET xmloption = content;
SET client_min_messages = warning;
SET row_security = off;

SET default_tablespace = '';

SET default_table_access_method = heap;

--
-- Name: action_items; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.action_items (
    is_verified boolean NOT NULL,
    due_date timestamp(6) with time zone,
    assignee_speaker_id uuid,
    assignee_user_id uuid,
    id uuid NOT NULL,
    meeting_id uuid NOT NULL,
    processing_job_id uuid NOT NULL,
    source_transcript_id uuid,
    assignment_provenance character varying(32),
    assignee_name character varying(255),
    deadline_raw text,
    status character varying(255) NOT NULL,
    task_name text NOT NULL,
    source_refs jsonb
);


--
-- Name: ai_usage; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.ai_usage (
    estimated_cost double precision,
    fallback_used boolean NOT NULL,
    cpu_usage bigint,
    created_at timestamp(6) with time zone NOT NULL,
    input_tokens bigint,
    output_tokens bigint,
    processing_time_ms bigint,
    ram_usage bigint,
    total_tokens bigint,
    vram_usage bigint,
    id uuid NOT NULL,
    job_id uuid NOT NULL,
    meeting_id uuid,
    request_id uuid,
    status character varying(20) NOT NULL,
    provider character varying(32),
    token_source character varying(64),
    error_code character varying(100),
    model_config_version character varying(100),
    task_type character varying(100),
    prompt_version character varying(120),
    model_name character varying(255) NOT NULL,
    model_version character varying(255)
);


--
-- Name: context_payloads; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.context_payloads (
    id uuid NOT NULL,
    meeting_id uuid,
    payload jsonb NOT NULL
);


--
-- Name: folders; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.folders (
    created_at timestamp(6) with time zone NOT NULL,
    updated_at timestamp(6) with time zone NOT NULL,
    id uuid NOT NULL,
    parent_id uuid,
    user_id uuid NOT NULL,
    name character varying(100) NOT NULL,
    name_key character varying(100) NOT NULL
);


--
-- Name: job_dispatch_outbox; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.job_dispatch_outbox (
    attempt_count integer NOT NULL,
    available_at timestamp(6) with time zone NOT NULL,
    created_at timestamp(6) with time zone NOT NULL,
    dispatched_at timestamp(6) with time zone,
    id uuid NOT NULL,
    job_id uuid NOT NULL,
    last_error character varying(1000)
);


--
-- Name: job_stages; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.job_stages (
    retry_count integer NOT NULL,
    completed_at timestamp(6) with time zone,
    created_at timestamp(6) with time zone NOT NULL,
    started_at timestamp(6) with time zone,
    updated_at timestamp(6) with time zone,
    id uuid NOT NULL,
    job_id uuid NOT NULL,
    error_code character varying(255),
    error_message character varying(255),
    stage character varying(255) NOT NULL,
    status character varying(255) NOT NULL,
    CONSTRAINT job_stages_stage_check CHECK (((stage)::text = ANY ((ARRAY['FFMPEG'::character varying, 'WEBRTC'::character varying, 'PYANNOTE'::character varying, 'OUTPUT'::character varying])::text[]))),
    CONSTRAINT job_stages_status_check CHECK (((status)::text = ANY ((ARRAY['PENDING'::character varying, 'PROCESSING'::character varying, 'RETRYING'::character varying, 'PAUSED'::character varying, 'CANCELLED'::character varying, 'SUCCESS'::character varying, 'FAILED'::character varying, 'SKIPPED'::character varying])::text[])))
);


--
-- Name: media_file; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.media_file (
    duration_seconds integer,
    fingerprint_version integer,
    created_at timestamp(6) with time zone,
    deleted_at timestamp(6) with time zone,
    file_size_bytes bigint NOT NULL,
    purge_at timestamp(6) with time zone,
    deleted_by uuid,
    id uuid NOT NULL,
    uploaded_by uuid NOT NULL,
    workspace_id uuid NOT NULL,
    previous_status character varying(50),
    checksum_sha256 character varying(64),
    quick_fingerprint character varying(64),
    mime_type character varying(100) NOT NULL,
    original_name character varying(500) NOT NULL,
    object_key character varying(1000) NOT NULL,
    multipart_upload_id character varying(255),
    status character varying(255)
);


--
-- Name: meeting_audit_logs; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.meeting_audit_logs (
    created_at timestamp(6) with time zone NOT NULL,
    actor_id uuid,
    entity_id uuid,
    id uuid NOT NULL,
    job_id uuid,
    meeting_id uuid NOT NULL,
    entity_type text,
    event_type text NOT NULL,
    field_name text,
    new_value text,
    old_value text
);


--
-- Name: meeting_slides; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.meeting_slides (
    timestamp_ms bigint NOT NULL,
    job_id uuid NOT NULL,
    meeting_id uuid NOT NULL,
    slide_id uuid NOT NULL,
    topic character varying(500),
    object_key character varying(1024) NOT NULL,
    ocr_text text,
    keywords jsonb
);


--
-- Name: meeting_summaries; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.meeting_summaries (
    created_at timestamp(6) with time zone,
    id uuid NOT NULL,
    meeting_id uuid NOT NULL,
    processing_job_id uuid NOT NULL,
    executive_summary text,
    raw_llm_response jsonb
);


--
-- Name: meetings; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.meetings (
    created_at timestamp(6) with time zone,
    delete_at timestamp(6) with time zone,
    updated_at timestamp(6) with time zone,
    active_job_id uuid,
    folder_id uuid,
    id uuid NOT NULL,
    media_file_id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    status character varying(30) NOT NULL,
    processing_mode character varying(50),
    title character varying(500) NOT NULL,
    CONSTRAINT meetings_status_check CHECK (((status)::text = ANY ((ARRAY['UNPROCESSED'::character varying, 'PENDING'::character varying, 'PROCESSING'::character varying, 'PAUSE_REQUESTED'::character varying, 'PAUSED'::character varying, 'CANCEL_REQUESTED'::character varying, 'CANCELLED'::character varying, 'COMPLETED'::character varying, 'FAILED'::character varying])::text[])))
);


--
-- Name: ocr_results; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.ocr_results (
    id uuid NOT NULL,
    keyframe_id uuid NOT NULL,
    extracted_text text
);


--
-- Name: pending_media_uploads; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.pending_media_uploads (
    created_at timestamp(6) with time zone NOT NULL,
    expires_at timestamp(6) with time zone NOT NULL,
    file_size_bytes bigint NOT NULL,
    id uuid NOT NULL,
    user_id uuid NOT NULL,
    status character varying(20) NOT NULL,
    file_name character varying(500) NOT NULL,
    title character varying(500),
    object_key character varying(1000) NOT NULL,
    mime_type character varying(255) NOT NULL
);


--
-- Name: processing_jobs; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.processing_jobs (
    retry_count integer NOT NULL,
    cancel_requested_at timestamp(6) with time zone,
    created_at timestamp(6) with time zone NOT NULL,
    event_sequence bigint DEFAULT 0 NOT NULL,
    failed_at timestamp(6) with time zone,
    last_heartbeat_at timestamp(6) with time zone,
    last_retry_at timestamp(6) with time zone,
    lease_expires_at timestamp(6) with time zone,
    pause_requested_at timestamp(6) with time zone,
    updated_at timestamp(6) with time zone,
    execution_id uuid,
    id uuid NOT NULL,
    media_file_id uuid NOT NULL,
    meeting_id uuid NOT NULL,
    ai_model_config_version character varying(100),
    ai_prompt_version character varying(120),
    ai_model_identifier character varying(255),
    current_stage character varying(255),
    error_code character varying(255),
    error_message character varying(255),
    status character varying(255) NOT NULL,
    CONSTRAINT processing_jobs_current_stage_check CHECK (((current_stage)::text = ANY ((ARRAY['FFMPEG'::character varying, 'WEBRTC'::character varying, 'PYANNOTE'::character varying, 'OUTPUT'::character varying])::text[]))),
    CONSTRAINT processing_jobs_status_check CHECK (((status)::text = ANY ((ARRAY['PENDING'::character varying, 'QUEUED'::character varying, 'RUNNING'::character varying, 'PROCESSING'::character varying, 'RETRYING'::character varying, 'PAUSE_REQUESTED'::character varying, 'PAUSED'::character varying, 'CANCEL_REQUESTED'::character varying, 'CANCELLED'::character varying, 'COMPLETED'::character varying, 'FAILED'::character varying, 'DLQ'::character varying])::text[])))
);


--
-- Name: prompt_registry; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.prompt_registry (
    is_active boolean NOT NULL,
    created_at timestamp(6) with time zone NOT NULL,
    published_at timestamp(6) with time zone,
    id uuid NOT NULL,
    lifecycle_status character varying(16) NOT NULL,
    prompt_version character varying(80) NOT NULL,
    output_schema_version character varying(120) NOT NULL,
    prompt_identifier character varying(160) NOT NULL,
    prompt_content text NOT NULL,
    variables_json text NOT NULL
);


--
-- Name: public_share_links; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.public_share_links (
    created_at timestamp(6) with time zone NOT NULL,
    expires_at timestamp(6) with time zone,
    revoked_at timestamp(6) with time zone,
    updated_at timestamp(6) with time zone NOT NULL,
    created_by uuid NOT NULL,
    id uuid NOT NULL,
    meeting_id uuid NOT NULL,
    status character varying(20) NOT NULL,
    token_hash character varying(64) NOT NULL,
    passcode_hash character varying(100),
    CONSTRAINT public_share_links_status_check CHECK (((status)::text = ANY ((ARRAY['ACTIVE'::character varying, 'REVOKED'::character varying])::text[])))
);


--
-- Name: refresh_tokens; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.refresh_tokens (
    revoked boolean NOT NULL,
    created_at timestamp(6) with time zone NOT NULL,
    expiry_date timestamp(6) with time zone NOT NULL,
    id uuid NOT NULL,
    user_id uuid NOT NULL,
    token character varying(500) NOT NULL
);


--
-- Name: share_link_audits; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.share_link_audits (
    created_at timestamp(6) with time zone NOT NULL,
    actor_id uuid NOT NULL,
    id uuid NOT NULL,
    share_link_id uuid NOT NULL,
    action character varying(30) NOT NULL,
    metadata character varying(500),
    CONSTRAINT share_link_audits_action_check CHECK (((action)::text = ANY ((ARRAY['CREATE'::character varying, 'UPDATE_EXPIRY'::character varying, 'UPDATE_PASSCODE'::character varying, 'REVOKE'::character varying])::text[])))
);


--
-- Name: slide_keyframes; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.slide_keyframes (
    size_bytes bigint,
    timestamp_ms bigint NOT NULL,
    id uuid NOT NULL,
    meeting_id uuid NOT NULL,
    checksum_sha256 character varying(64),
    image_object_key character varying(1000) NOT NULL,
    content_type character varying(255)
);


--
-- Name: speaker_segments; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.speaker_segments (
    end_time double precision NOT NULL,
    start_time double precision NOT NULL,
    id uuid NOT NULL,
    meeting_id uuid NOT NULL,
    speaker_label character varying(100) NOT NULL
);


--
-- Name: speakers; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.speakers (
    id uuid NOT NULL,
    meeting_id uuid NOT NULL,
    ai_label character varying(100) NOT NULL,
    real_name character varying(255)
);


--
-- Name: transcripts; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.transcripts (
    confidence_score numeric(4,3),
    end_time_ms bigint NOT NULL,
    start_time_ms bigint NOT NULL,
    id uuid NOT NULL,
    meeting_id uuid NOT NULL,
    processing_job_id uuid NOT NULL,
    speaker_id uuid,
    attribution_status character varying(40) NOT NULL,
    text_content text NOT NULL
);


--
-- Name: upload_sessions; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.upload_sessions (
    received_chunks integer NOT NULL,
    total_chunks integer NOT NULL,
    created_at timestamp(6) with time zone,
    updated_at timestamp(6) with time zone,
    id uuid NOT NULL,
    user_id uuid NOT NULL,
    status character varying(50) NOT NULL,
    CONSTRAINT upload_sessions_status_check CHECK (((status)::text = ANY ((ARRAY['INITIATED'::character varying, 'UPLOADING'::character varying, 'PAUSED'::character varying, 'READY_TO_MERGE'::character varying, 'MERGING'::character varying, 'COMPLETED'::character varying, 'MERGE_FAILED'::character varying, 'FAILED'::character varying, 'CANCELLED'::character varying])::text[])))
);


--
-- Name: users; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.users (
    is_active boolean,
    created_at timestamp(6) with time zone,
    delete_at timestamp(6) with time zone,
    token_version bigint NOT NULL,
    updated_at timestamp(6) with time zone,
    id uuid NOT NULL,
    auth_provider character varying(20) NOT NULL,
    user_code character varying(30) NOT NULL,
    avatar_url character varying(500),
    department character varying(255),
    email character varying(255),
    full_name character varying(255) NOT NULL,
    password_hash character varying(255),
    phone character varying(255),
    "position" character varying(255),
    provider_id character varying(255)
);


--
-- Name: workspace_members; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.workspace_members (
    joined_at timestamp(6) with time zone,
    id uuid NOT NULL,
    user_id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    role character varying(50)
);


--
-- Name: action_items action_items_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.action_items
    ADD CONSTRAINT action_items_pkey PRIMARY KEY (id);


--
-- Name: ai_usage ai_usage_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.ai_usage
    ADD CONSTRAINT ai_usage_pkey PRIMARY KEY (id);


--
-- Name: context_payloads context_payloads_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.context_payloads
    ADD CONSTRAINT context_payloads_pkey PRIMARY KEY (id);


--
-- Name: folders folders_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.folders
    ADD CONSTRAINT folders_pkey PRIMARY KEY (id);


--
-- Name: job_dispatch_outbox job_dispatch_outbox_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.job_dispatch_outbox
    ADD CONSTRAINT job_dispatch_outbox_pkey PRIMARY KEY (id);


--
-- Name: job_stages job_stages_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.job_stages
    ADD CONSTRAINT job_stages_pkey PRIMARY KEY (id);


--
-- Name: media_file media_file_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.media_file
    ADD CONSTRAINT media_file_pkey PRIMARY KEY (id);


--
-- Name: meeting_audit_logs meeting_audit_logs_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.meeting_audit_logs
    ADD CONSTRAINT meeting_audit_logs_pkey PRIMARY KEY (id);


--
-- Name: meeting_slides meeting_slides_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.meeting_slides
    ADD CONSTRAINT meeting_slides_pkey PRIMARY KEY (slide_id);


--
-- Name: meeting_summaries meeting_summaries_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.meeting_summaries
    ADD CONSTRAINT meeting_summaries_pkey PRIMARY KEY (id);


--
-- Name: meetings meetings_media_file_id_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.meetings
    ADD CONSTRAINT meetings_media_file_id_key UNIQUE (media_file_id);


--
-- Name: meetings meetings_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.meetings
    ADD CONSTRAINT meetings_pkey PRIMARY KEY (id);


--
-- Name: ocr_results ocr_results_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.ocr_results
    ADD CONSTRAINT ocr_results_pkey PRIMARY KEY (id);


--
-- Name: pending_media_uploads pending_media_uploads_object_key_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.pending_media_uploads
    ADD CONSTRAINT pending_media_uploads_object_key_key UNIQUE (object_key);


--
-- Name: pending_media_uploads pending_media_uploads_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.pending_media_uploads
    ADD CONSTRAINT pending_media_uploads_pkey PRIMARY KEY (id);


--
-- Name: processing_jobs processing_jobs_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.processing_jobs
    ADD CONSTRAINT processing_jobs_pkey PRIMARY KEY (id);


--
-- Name: prompt_registry prompt_registry_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.prompt_registry
    ADD CONSTRAINT prompt_registry_pkey PRIMARY KEY (id);


--
-- Name: public_share_links public_share_links_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.public_share_links
    ADD CONSTRAINT public_share_links_pkey PRIMARY KEY (id);


--
-- Name: public_share_links public_share_links_token_hash_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.public_share_links
    ADD CONSTRAINT public_share_links_token_hash_key UNIQUE (token_hash);


--
-- Name: refresh_tokens refresh_tokens_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.refresh_tokens
    ADD CONSTRAINT refresh_tokens_pkey PRIMARY KEY (id);


--
-- Name: refresh_tokens refresh_tokens_token_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.refresh_tokens
    ADD CONSTRAINT refresh_tokens_token_key UNIQUE (token);


--
-- Name: share_link_audits share_link_audits_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.share_link_audits
    ADD CONSTRAINT share_link_audits_pkey PRIMARY KEY (id);


--
-- Name: slide_keyframes slide_keyframes_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.slide_keyframes
    ADD CONSTRAINT slide_keyframes_pkey PRIMARY KEY (id);


--
-- Name: speaker_segments speaker_segments_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.speaker_segments
    ADD CONSTRAINT speaker_segments_pkey PRIMARY KEY (id);


--
-- Name: speakers speakers_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.speakers
    ADD CONSTRAINT speakers_pkey PRIMARY KEY (id);


--
-- Name: transcripts transcripts_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.transcripts
    ADD CONSTRAINT transcripts_pkey PRIMARY KEY (id);


--
-- Name: upload_sessions upload_sessions_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.upload_sessions
    ADD CONSTRAINT upload_sessions_pkey PRIMARY KEY (id);


--
-- Name: prompt_registry uq_prompt_registry_identifier_version; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.prompt_registry
    ADD CONSTRAINT uq_prompt_registry_identifier_version UNIQUE (prompt_identifier, prompt_version);


--
-- Name: users users_email_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.users
    ADD CONSTRAINT users_email_key UNIQUE (email);


--
-- Name: users users_phone_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.users
    ADD CONSTRAINT users_phone_key UNIQUE (phone);


--
-- Name: users users_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.users
    ADD CONSTRAINT users_pkey PRIMARY KEY (id);


--
-- Name: users users_provider_id_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.users
    ADD CONSTRAINT users_provider_id_key UNIQUE (provider_id);


--
-- Name: users users_user_code_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.users
    ADD CONSTRAINT users_user_code_key UNIQUE (user_code);


--
-- Name: workspace_members workspace_members_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_members
    ADD CONSTRAINT workspace_members_pkey PRIMARY KEY (id);


--
-- Name: idx_pending_media_expiry; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_pending_media_expiry ON public.pending_media_uploads USING btree (status, expires_at);


--
-- Name: idx_pending_media_user_status; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_pending_media_user_status ON public.pending_media_uploads USING btree (user_id, status);


--
-- PostgreSQL database dump complete
--



SET search_path = public;


-- Ordered source: migrations/20261008_job_execution_lease.sql

ALTER TABLE processing_jobs
    ADD COLUMN IF NOT EXISTS execution_id UUID,
    ADD COLUMN IF NOT EXISTS lease_expires_at TIMESTAMP WITH TIME ZONE,
    ADD COLUMN IF NOT EXISTS pause_requested_at TIMESTAMP WITH TIME ZONE,
    ADD COLUMN IF NOT EXISTS cancel_requested_at TIMESTAMP WITH TIME ZONE;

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
    ON job_dispatch_outbox (available_at, created_at)
    WHERE dispatched_at IS NULL;



-- Ordered source: migrations/20261028_meeting_folders.sql
CREATE TABLE IF NOT EXISTS folders (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id),
    name VARCHAR(100) NOT NULL,
    name_key VARCHAR(100) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_folders_user_name_key UNIQUE (user_id, name_key)
);

CREATE INDEX IF NOT EXISTS idx_folders_user_id ON folders(user_id);

ALTER TABLE meetings
    ADD COLUMN IF NOT EXISTS folder_id UUID NULL REFERENCES folders(id);

CREATE INDEX IF NOT EXISTS idx_meetings_folder_id ON meetings(folder_id);


-- Ordered source: migrations/20261028_folder_hierarchy.sql
ALTER TABLE folders
    ADD COLUMN IF NOT EXISTS parent_id UUID NULL;

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'uq_folders_id_user' AND conrelid = 'folders'::regclass) THEN
        ALTER TABLE folders ADD CONSTRAINT uq_folders_id_user UNIQUE (id, user_id);
    END IF;
END $$;

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'fk_folders_parent' AND conrelid = 'folders'::regclass) THEN
        ALTER TABLE folders
            ADD CONSTRAINT fk_folders_parent
            FOREIGN KEY (parent_id, user_id) REFERENCES folders(id, user_id);
    END IF;
END $$;

ALTER TABLE folders
    DROP CONSTRAINT IF EXISTS uk_folders_user_name_key;

CREATE UNIQUE INDEX IF NOT EXISTS uk_folders_user_parent_name_key
    ON folders (user_id, COALESCE(parent_id, '00000000-0000-0000-0000-000000000000'::uuid), name_key);

CREATE INDEX IF NOT EXISTS idx_folders_parent_id ON folders(parent_id);


-- Ordered source: migrations/20261028_pending_media_uploads.sql
CREATE TABLE IF NOT EXISTS pending_media_uploads (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL,
    object_key VARCHAR(1000) NOT NULL UNIQUE,
    file_name VARCHAR(500) NOT NULL,
    file_size_bytes BIGINT NOT NULL,
    mime_type VARCHAR(255) NOT NULL,
    title VARCHAR(500),
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_pending_media_user_status
    ON pending_media_uploads (user_id, status);

CREATE INDEX IF NOT EXISTS idx_pending_media_expiry
    ON pending_media_uploads (status, expires_at);


-- Ordered source: migrations/20261105_action_item_llm_metadata.sql

ALTER TABLE action_items
    ADD COLUMN IF NOT EXISTS deadline_raw TEXT,
    ADD COLUMN IF NOT EXISTS source_refs JSONB;

UPDATE action_items
SET source_refs = jsonb_build_array('TRANSCRIPT:' || source_transcript_id::text)
WHERE source_refs IS NULL
  AND source_transcript_id IS NOT NULL;

WITH candidates AS (
    SELECT
        ai.id AS action_item_id,
        action.value AS raw_action,
        COUNT(*) OVER (PARTITION BY ai.id) AS match_count
    FROM action_items ai
    JOIN meeting_summaries summary
      ON summary.processing_job_id = ai.processing_job_id
    CROSS JOIN LATERAL jsonb_array_elements(
        CASE
            WHEN jsonb_typeof(summary.raw_llm_response -> 'meetingSummary' -> 'action_items') = 'array'
            THEN summary.raw_llm_response -> 'meetingSummary' -> 'action_items'
            ELSE '[]'::jsonb
        END
    ) AS action(value)
    WHERE action.value ->> 'title' = ai.task_name
      AND jsonb_typeof(action.value -> 'source_refs') = 'array'
      AND (
          ai.source_transcript_id IS NULL
          OR (action.value -> 'source_refs') @> jsonb_build_array('TRANSCRIPT:' || ai.source_transcript_id::text)
      )
)
UPDATE action_items ai
SET source_refs = candidates.raw_action -> 'source_refs',
    deadline_raw = COALESCE(ai.deadline_raw, NULLIF(candidates.raw_action ->> 'deadline_raw', ''))
FROM candidates
WHERE candidates.action_item_id = ai.id
  AND candidates.match_count = 1;

UPDATE action_items
SET source_refs = '[]'::jsonb
WHERE source_refs IS NULL;



-- Ordered source: migrations/20261106_speaker_identity_sync.sql

ALTER TABLE action_items
    ADD COLUMN IF NOT EXISTS assignee_speaker_id UUID,
    ADD COLUMN IF NOT EXISTS assignment_provenance VARCHAR(32);

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'uq_speakers_meeting_speaker_id'
          AND conrelid = 'public.speakers'::regclass
    ) THEN
        ALTER TABLE speakers
            ADD CONSTRAINT uq_speakers_meeting_speaker_id UNIQUE (meeting_id, id);
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'fk_action_items_assignee_speaker'
          AND conrelid = 'public.action_items'::regclass
    ) THEN
        ALTER TABLE action_items
            ADD CONSTRAINT fk_action_items_assignee_speaker
            FOREIGN KEY (meeting_id, assignee_speaker_id)
            REFERENCES speakers (meeting_id, id);
    END IF;
END $$;

CREATE INDEX IF NOT EXISTS idx_action_items_assignee_speaker
    ON action_items (assignee_speaker_id)
    WHERE assignee_speaker_id IS NOT NULL;



-- Ordered source: migrations/20261113_public_share_links.sql
-- Bảng link giữ hash token/passcode; không có cột chứa secret dạng plaintext.
CREATE TABLE IF NOT EXISTS public_share_links (
    id UUID PRIMARY KEY,
    meeting_id UUID NOT NULL REFERENCES meetings(id) ON DELETE CASCADE,
    created_by UUID NOT NULL REFERENCES users(id),
    token_hash VARCHAR(64) NOT NULL UNIQUE,
    passcode_hash VARCHAR(100),
    status VARCHAR(20) NOT NULL CHECK (status IN ('ACTIVE', 'REVOKED')),
    expires_at TIMESTAMP WITH TIME ZONE,
    revoked_at TIMESTAMP WITH TIME ZONE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_public_share_links_meeting_created
    ON public_share_links (meeting_id, created_at DESC);

-- Audit lưu loại thao tác và metadata không nhạy cảm để phục vụ lịch sử quản lý link.
CREATE TABLE IF NOT EXISTS share_link_audits (
    id UUID PRIMARY KEY,
    share_link_id UUID NOT NULL REFERENCES public_share_links(id) ON DELETE CASCADE,
    actor_id UUID NOT NULL REFERENCES users(id),
    action VARCHAR(30) NOT NULL CHECK (action IN ('CREATE', 'UPDATE_EXPIRY', 'UPDATE_PASSCODE', 'REVOKE')),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    metadata VARCHAR(500)
);

CREATE INDEX IF NOT EXISTS idx_share_link_audits_link_created
    ON share_link_audits (share_link_id, created_at);


-- Ordered source: migrations/20261117_transcripts_fts_index.sql
-- Tạo GIN index cho Transcript sau khi xác nhận bảng và cấu hình tìm kiếm tồn tại.
-- Định nghĩa index được báo cáo trước đó chưa được kiểm tra lại trực tiếp vì PostgreSQL hiện không truy cập được.
-- Rollback, chỉ chạy sau khi xác nhận migration này đã tạo index: DROP INDEX IF EXISTS public.idx_transcripts_fts;
DO $$ -- Kiểm tra điều kiện và tránh thay thế hoặc tạo trùng index tìm kiếm hiện có.
DECLARE -- Khai báo biến dùng để kiểm tra catalog của bảng và index trong schema public.
    transcript_relation REGCLASS; -- Lưu định danh bảng transcript sau khi tìm thấy trong database.
    named_index_exists BOOLEAN; -- Ghi nhận tên index dự kiến đã được sử dụng hay chưa.
    named_index_matches BOOLEAN; -- Ghi nhận index cùng tên có đúng biểu thức GIN và đang hợp lệ hay không.
    equivalent_index_exists BOOLEAN; -- Ghi nhận index GIN cùng biểu thức dù tên index khác.
    equivalent_index_valid BOOLEAN; -- Ghi nhận index tương đương có sẵn sàng phục vụ truy vấn hay không.
BEGIN -- Bắt đầu xác minh điều kiện trước khi thực hiện lệnh tạo index.
    transcript_relation := to_regclass('public.transcripts'); -- Tìm bảng transcript trong schema public.
    IF transcript_relation IS NULL THEN -- Dừng nếu bảng không tồn tại thay vì đoán cấu trúc database.
        RAISE EXCEPTION 'Required table public.transcripts does not exist'; -- Báo điều kiện schema bắt buộc chưa được đáp ứng.
    END IF; -- Kết thúc kiểm tra sự tồn tại của bảng.
    IF NOT EXISTS (SELECT 1 FROM pg_ts_config WHERE cfgname = 'simple') THEN -- Xác nhận cấu hình simple được dùng trong biểu thức index.
        RAISE EXCEPTION 'Required text search configuration simple does not exist'; -- Không tự chọn cấu hình khác khi simple không có.
    END IF; -- Kết thúc kiểm tra cấu hình tìm kiếm.
    IF NOT EXISTS (SELECT 1 FROM pg_attribute WHERE attrelid = transcript_relation AND attname = 'text_content' AND attnum > 0 AND NOT attisdropped AND atttypid = 'text'::regtype AND attnotnull) THEN -- Xác nhận cột nội dung có đúng kiểu TEXT và NOT NULL như khai báo source.
        RAISE EXCEPTION 'Expected public.transcripts.text_content to be TEXT NOT NULL'; -- Dừng nếu schema thật khác với mapping trong source.
    END IF; -- Kết thúc kiểm tra cột nội dung.
    SELECT to_regclass('public.idx_transcripts_fts') IS NOT NULL INTO named_index_exists; -- Kiểm tra tên index dự kiến đã tồn tại trong schema public chưa.
    SELECT EXISTS (SELECT 1 FROM pg_index i JOIN pg_class idx ON idx.oid = i.indexrelid JOIN pg_am am ON am.oid = idx.relam WHERE idx.oid = to_regclass('public.idx_transcripts_fts') AND i.indrelid = transcript_relation AND am.amname = 'gin' AND i.indnatts = 1 AND i.indnkeyatts = 1 AND i.indpred IS NULL AND pg_get_expr(i.indexprs, i.indrelid) = 'to_tsvector(''simple''::regconfig, text_content)' AND i.indisvalid AND i.indisready) INTO named_index_matches; -- Kiểm tra định nghĩa và trạng thái index thay vì chỉ dựa vào tên.
    IF named_index_exists AND NOT named_index_matches THEN -- Bảo vệ đối tượng đã tồn tại nhưng có định nghĩa hoặc trạng thái khác.
        RAISE EXCEPTION 'public.idx_transcripts_fts exists but is not the expected valid GIN expression index'; -- Yêu cầu xem xét thủ công thay vì thay thế index.
    END IF; -- Kết thúc kiểm tra an toàn cho index cùng tên.
    IF named_index_matches THEN -- Giữ nguyên index cùng tên nếu đã đúng và đang hoạt động.
        RAISE NOTICE 'Valid public.idx_transcripts_fts already exists; leaving it unchanged'; -- Thông báo migration không cần tạo lại index.
    ELSE -- Tìm index tương đương dưới tên khác trước khi tạo mới.
        SELECT EXISTS (SELECT 1 FROM pg_index i JOIN pg_class idx ON idx.oid = i.indexrelid JOIN pg_am am ON am.oid = idx.relam WHERE i.indrelid = transcript_relation AND am.amname = 'gin' AND i.indnatts = 1 AND i.indnkeyatts = 1 AND i.indpred IS NULL AND pg_get_expr(i.indexprs, i.indrelid) = 'to_tsvector(''simple''::regconfig, text_content)') INTO equivalent_index_exists; -- Phát hiện index biểu thức bị trùng dù khác tên.
        SELECT EXISTS (SELECT 1 FROM pg_index i JOIN pg_class idx ON idx.oid = i.indexrelid JOIN pg_am am ON am.oid = idx.relam WHERE i.indrelid = transcript_relation AND am.amname = 'gin' AND i.indnatts = 1 AND i.indnkeyatts = 1 AND i.indpred IS NULL AND pg_get_expr(i.indexprs, i.indrelid) = 'to_tsvector(''simple''::regconfig, text_content)' AND i.indisvalid AND i.indisready) INTO equivalent_index_valid; -- Kiểm tra index tương đương có thể phục vụ truy vấn hay không.
        IF equivalent_index_exists AND NOT equivalent_index_valid THEN -- Dừng nếu index trùng biểu thức đang lỗi để tránh tạo thêm index trùng.
            RAISE EXCEPTION 'An equivalent transcript GIN index exists but is not valid and ready'; -- Không tự sửa index lỗi khi chưa được đánh giá.
        ELSIF equivalent_index_valid THEN -- Giữ index tương đương đang hoạt động dù nó có tên khác.
            RAISE NOTICE 'An equivalent valid transcript GIN index already exists; leaving it unchanged'; -- Tránh tạo index trùng lặp.
        ELSE -- Chỉ tạo index sau khi các kiểm tra schema và trùng lặp đều đạt.
            EXECUTE 'CREATE INDEX idx_transcripts_fts ON public.transcripts USING GIN (to_tsvector(''simple''::regconfig, text_content))'; -- Tạo expression index được báo cáo mà không sửa code ứng dụng.
        END IF; -- Kết thúc xử lý index tương đương.
    END IF; -- Kết thúc bước giữ nguyên hoặc tạo index.
END $$; -- Kết thúc khối migration PostgreSQL có kiểm tra điều kiện.


-- Ordered source: migrations/20261118_processing_job_event_sequence.sql
-- Repair event_sequence for existing PostgreSQL databases before starting
-- Spring Boot with Hibernate ddl-auto=update. Safe to run more than once.
-- A fresh database without processing_jobs is left untouched; Hibernate will
-- create the table and @ColumnDefault("0") supplies the matching default.

DO $$
DECLARE
    job_table regclass := to_regclass('processing_jobs');
BEGIN
    IF job_table IS NULL THEN
        RAISE NOTICE 'processing_jobs does not exist; Hibernate will create it with event_sequence';
    ELSE
        EXECUTE format('ALTER TABLE %s ADD COLUMN IF NOT EXISTS event_sequence BIGINT DEFAULT 0', job_table);

        EXECUTE format('UPDATE %s SET event_sequence = 0 WHERE event_sequence IS NULL', job_table);

        EXECUTE format('ALTER TABLE %s ALTER COLUMN event_sequence SET DEFAULT 0, '
                || 'ALTER COLUMN event_sequence SET NOT NULL', job_table);
    END IF;
END
$$;



-- Ordered source: migrations/20261125_meeting_audit_review_values.sql

-- Chạy sau migration 20261124_meeting_audit_prompt_registry.sql, nơi tạo bảng này.
-- Mỗi sự kiện HUMAN_REVIEW_SAVE lưu một dòng cho mỗi trường thực sự thay đổi.
-- Các cột mới cho phép NULL để giữ tương thích với những bản ghi audit cũ.
ALTER TABLE meeting_audit_logs
    -- Loại và UUID của bản ghi được sửa. Loại là SUMMARY hoặc ACTION_ITEM.
    ADD COLUMN IF NOT EXISTS entity_type TEXT,
    ADD COLUMN IF NOT EXISTS entity_id UUID,
    -- Tên trường trong Review-Save, ví dụ title tương ứng với action_items.task_name.
    ADD COLUMN IF NOT EXISTS field_name TEXT,
    -- Giá trị đọc từ database trước và sau khi lưu. SQL NULL biểu thị trường chưa có giá trị.
    ADD COLUMN IF NOT EXISTS old_value TEXT,
    ADD COLUMN IF NOT EXISTS new_value TEXT,
    -- UUID của người dùng đã xác thực thực hiện thao tác lưu.
    ADD COLUMN IF NOT EXISTS actor_id UUID;



-- Ordered source: migrations/20261125_review_audit_job_id.sql

-- Chạy sau 20261125_meeting_audit_review_values.sql. Audit cũ giữ nguyên khi chưa có Job.
ALTER TABLE meeting_audit_logs
    ADD COLUMN IF NOT EXISTS job_id UUID;



-- Ordered source: migrations/20261210_wp02_prompt_and_model_pinning.sql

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



-- Ordered source: src/main/resources/schema.sql
-- Keep the database enum check in sync with JobStatus. Hibernate's update mode
-- does not replace an already-created enum check constraint when enum values change.
-- Keep replacement of both checks atomic so a failed validation cannot leave
-- an existing table without its prior status guard.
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


-- Ordered source: migrations/20261215_wp07_predev_entity_first_fk_reconciliation.sql
-- Complete source-declared FKs/checks that CREATE TABLE IF NOT EXISTS scripts
-- can miss after Hibernate has already created their entity tables.
-- Run only after read-only schema inspection. This migration never drops or
-- rewrites an FK; incompatible delete semantics fail closed for owner review.

DO $$
DECLARE
    spec RECORD;
    child_relation REGCLASS;
    parent_relation REGCLASS;
    child_attnum SMALLINT;
    parent_attnum SMALLINT;
    source_fk_count INTEGER;
    existing_fk RECORD;
    check_spec RECORD;
    check_relation REGCLASS;
    check_is_valid BOOLEAN;
BEGIN
    IF to_regclass('public.object_registry') IS NULL THEN
        RAISE EXCEPTION 'Required table public.object_registry is missing';
    END IF;

    -- These constraints are also declared inline in the selected SQL sources.
    -- Add missing checks, then validate every canonical check before completion.
    FOR check_spec IN
        SELECT * FROM (VALUES
            ('object_registry', 'ck_object_registry_state',
                'state IN (''PENDING'', ''UPLOADING'', ''READY'', ''MARKED_FOR_DELETION'', ''DELETED'')'),
            ('object_registry', 'ck_object_registry_ready_integrity',
                'state <> ''READY'' OR (size_bytes IS NOT NULL AND size_bytes >= 0 AND checksum ~ ''^[0-9a-f]{64}$'')'),
            ('public_share_links', 'public_share_links_status_check',
                'status IN (''ACTIVE'', ''REVOKED'')'),
            ('share_link_audits', 'share_link_audits_action_check',
                'action IN (''CREATE'', ''UPDATE_EXPIRY'', ''UPDATE_PASSCODE'', ''REVOKE'')')
        ) AS expected(table_name, constraint_name, check_expression)
    LOOP
        check_relation := to_regclass(format('public.%I', check_spec.table_name));
        IF check_relation IS NULL THEN
            RAISE EXCEPTION 'Required check relation public.% is missing', check_spec.table_name;
        END IF;

        SELECT c.convalidated INTO check_is_valid
        FROM pg_constraint c
        WHERE c.conrelid = check_relation
          AND c.contype = 'c'
          AND c.conname = check_spec.constraint_name;
        IF check_is_valid IS NULL THEN
            EXECUTE format('ALTER TABLE %s ADD CONSTRAINT %I CHECK (%s) NOT VALID',
                check_relation, check_spec.constraint_name, check_spec.check_expression);
            check_is_valid := FALSE;
        END IF;
        IF NOT check_is_valid THEN
            EXECUTE format('ALTER TABLE %s VALIDATE CONSTRAINT %I',
                check_relation, check_spec.constraint_name);
        END IF;
    END LOOP;

    FOR spec IN
        SELECT * FROM (VALUES
            ('object_registry', 'owner_id', 'users', 'id',
                'fk_object_registry_owner_restrict', 'r', 'RESTRICT'),
            ('object_registry', 'meeting_id', 'meetings', 'id',
                'fk_object_registry_meeting_restrict', 'r', 'RESTRICT'),
            ('object_registry', 'job_id', 'processing_jobs', 'id',
                'fk_object_registry_job_restrict', 'r', 'RESTRICT'),
            ('object_registry', 'parent_object_id', 'object_registry', 'id',
                'fk_object_registry_parent_restrict', 'r', 'RESTRICT'),
            ('job_dispatch_outbox', 'job_id', 'processing_jobs', 'id',
                'fk_job_dispatch_outbox_job_cascade', 'c', 'CASCADE'),
            ('folders', 'user_id', 'users', 'id',
                'fk_folders_user_restrict', 'a', 'NO ACTION'),
            ('meetings', 'folder_id', 'folders', 'id',
                'fk_meetings_folder_restrict', 'a', 'NO ACTION'),
            ('public_share_links', 'meeting_id', 'meetings', 'id',
                'fk_public_share_links_meeting_cascade', 'c', 'CASCADE'),
            ('public_share_links', 'created_by', 'users', 'id',
                'fk_public_share_links_created_by', 'a', 'NO ACTION'),
            ('share_link_audits', 'share_link_id', 'public_share_links', 'id',
                'fk_share_link_audits_link_cascade', 'c', 'CASCADE'),
            ('share_link_audits', 'actor_id', 'users', 'id',
                'fk_share_link_audits_actor', 'a', 'NO ACTION'),
            ('object_audit_log', 'object_id', 'object_registry', 'id',
                'fk_object_audit_log_object_restrict', 'r', 'RESTRICT'),
            ('object_audit_log', 'performed_by', 'users', 'id',
                'fk_object_audit_log_performed_by_set_null', 'n', 'SET NULL')
        ) AS expected(child_table, child_column, parent_table, parent_column,
                      constraint_name, delete_action, delete_clause)
    LOOP
        child_relation := to_regclass(format('public.%I', spec.child_table));
        parent_relation := to_regclass(format('public.%I', spec.parent_table));
        IF child_relation IS NULL OR parent_relation IS NULL THEN
            RAISE EXCEPTION 'Required Object Registry FK relation is missing: %.% -> %.%',
                spec.child_table, spec.child_column, spec.parent_table, spec.parent_column;
        END IF;

        SELECT attnum INTO child_attnum
        FROM pg_attribute
        WHERE attrelid = child_relation AND attname = spec.child_column
          AND attnum > 0 AND NOT attisdropped;
        SELECT attnum INTO parent_attnum
        FROM pg_attribute
        WHERE attrelid = parent_relation AND attname = spec.parent_column
          AND attnum > 0 AND NOT attisdropped;
        IF child_attnum IS NULL OR parent_attnum IS NULL THEN
            RAISE EXCEPTION 'Required Object Registry FK column is missing: %.% -> %.%',
                spec.child_table, spec.child_column, spec.parent_table, spec.parent_column;
        END IF;

        SELECT COUNT(*) INTO source_fk_count
        FROM pg_constraint c
        WHERE c.conrelid = child_relation
          AND c.contype = 'f'
          AND c.conkey = ARRAY[child_attnum]::SMALLINT[];

        IF source_fk_count > 1 THEN
            RAISE EXCEPTION 'Multiple foreign keys use %.%; inspect and reconcile before continuing',
                spec.child_table, spec.child_column;
        ELSIF source_fk_count = 1 THEN
            SELECT c.* INTO existing_fk
            FROM pg_constraint c
            WHERE c.conrelid = child_relation
              AND c.contype = 'f'
              AND c.conkey = ARRAY[child_attnum]::SMALLINT[];

            IF existing_fk.conkey <> ARRAY[child_attnum]::SMALLINT[]
               OR existing_fk.confrelid <> parent_relation
               OR existing_fk.confkey <> ARRAY[parent_attnum]::SMALLINT[]
               OR existing_fk.confdeltype::TEXT <> spec.delete_action THEN
                RAISE EXCEPTION 'Incompatible FK on %.%: %; expected reference %.%(id) ON DELETE %',
                    spec.child_table, spec.child_column,
                    pg_get_constraintdef(existing_fk.oid),
                    spec.parent_table, spec.parent_column, spec.delete_clause;
            END IF;

            IF NOT existing_fk.convalidated THEN
                EXECUTE format('ALTER TABLE %s VALIDATE CONSTRAINT %I',
                    child_relation, existing_fk.conname);
            END IF;
        ELSE
            EXECUTE format(
                'ALTER TABLE %s ADD CONSTRAINT %I FOREIGN KEY (%I) REFERENCES %s (%I) ON DELETE %s',
                child_relation, spec.constraint_name, spec.child_column,
                parent_relation, spec.parent_column, spec.delete_clause);
        END IF;
    END LOOP;
END
$$;



-- Marker is committed atomically with the schema. The wrapper hashes this file and no-ops only
-- when the recorded version and exact file checksum match; a changed package fails closed.
CREATE TABLE public.smartrec_schema_bootstrap (
    id SMALLINT PRIMARY KEY CHECK (id = 1),
    schema_version VARCHAR(40) NOT NULL,
    script_sha256 CHAR(64) NOT NULL CHECK (script_sha256 ~ '^[0-9a-f]{64}$'),
    installed_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
INSERT INTO public.smartrec_schema_bootstrap (id, schema_version, script_sha256)
VALUES (1, :'bootstrap_version', :'bootstrap_sha256');
COMMIT;
