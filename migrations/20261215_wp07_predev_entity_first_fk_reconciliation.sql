-- Complete source-declared FKs/checks that CREATE TABLE IF NOT EXISTS scripts
-- can miss after Hibernate has already created their entity tables.
-- Run only after read-only schema inspection. This migration never drops or
-- rewrites an FK; incompatible delete semantics fail closed for owner review.
BEGIN;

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

COMMIT;
