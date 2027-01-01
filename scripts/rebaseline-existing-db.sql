-- =============================================================================
-- One-off: move an existing database onto the rebaselined migrations
-- (V1__baseline_schema.sql + V2__reference_data.sql).
--
-- Only for a database that is at the last old migration, V32, with the schema
-- main had before the rebaseline (the 2027-01-01 main, commit 2c90c06).
--
-- ORDER (see the rebaseline PR for the full runbook):
--   1. Stop the backend.
--   2. Back up:   pg_dump -Fc -d <db> -f before-rebaseline.dump
--   3. Check:     SELECT max(version::int) FROM flyway_schema_history WHERE success;  -- must be 32
--   4. Run this:  psql -v ON_ERROR_STOP=1 -d <db> -f scripts/rebaseline-existing-db.sql
--   5. Compare the schema with a fresh database built from V1, using
--      scripts/schema-fingerprint.sql on both (runbook step 5). The diff must be empty.
--
-- DATA LOSS: this drops ai_analysis_trace and food_gi_staging with their rows
-- (on the Mac database on 2027-01-01: 107 and 3926 rows). Only the backup keeps them.
--   6. Start the new build. Flyway sees no history table, baselines the database
--      at V2 (spring.flyway.baseline-version) and runs nothing; Hibernate validates.
--
-- ROLLBACK: restore the step-2 backup (pg_restore --clean). The dropped tables
-- and columns and the original history table names only come back from it.
-- =============================================================================

BEGIN;

-- Removed with the dead-code cleanup: nothing read these.
DROP TABLE IF EXISTS ai_analysis_trace;
DROP TABLE IF EXISTS food_gi_staging;
ALTER TABLE clinical_knowledge_chunk DROP COLUMN IF EXISTS insulin_type_tag;
ALTER TABLE clinical_knowledge_chunk DROP COLUMN IF EXISTS risk_class;

-- Keep the old history under another name: the new build starts without one.
-- Its primary key and index keep their names after a table rename
-- (flyway_schema_history_pk, flyway_schema_history_s_idx), and Flyway needs those
-- names for the new history table, so they are renamed too.
ALTER TABLE flyway_schema_history RENAME TO flyway_schema_history_pre_rebaseline;

DO $$
DECLARE r record;
BEGIN
    FOR r IN SELECT conname FROM pg_constraint
             WHERE conrelid = 'flyway_schema_history_pre_rebaseline'::regclass
               AND conname LIKE 'flyway_schema_history%'
               AND conname NOT LIKE 'flyway_schema_history_pre_rebaseline%'
    LOOP
        EXECUTE format('ALTER TABLE flyway_schema_history_pre_rebaseline RENAME CONSTRAINT %I TO %I',
                       r.conname, replace(r.conname, 'flyway_schema_history', 'flyway_schema_history_pre_rebaseline'));
    END LOOP;
    FOR r IN SELECT c.relname FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
             WHERE i.indrelid = 'flyway_schema_history_pre_rebaseline'::regclass
               AND c.relname LIKE 'flyway_schema_history%'
               AND c.relname NOT LIKE 'flyway_schema_history_pre_rebaseline%'
    LOOP
        EXECUTE format('ALTER INDEX %I RENAME TO %I',
                       r.relname, replace(r.relname, 'flyway_schema_history', 'flyway_schema_history_pre_rebaseline'));
    END LOOP;
END $$;

COMMIT;
