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
--   5. Compare the schema with a fresh database built from V1 + V2 (runbook step 5).
--   6. Start the new build. Flyway sees no history table, baselines the database
--      at V2 (spring.flyway.baseline-version) and runs nothing; Hibernate validates.
--
-- ROLLBACK before step 6: ALTER TABLE flyway_schema_history_pre_rebaseline
-- RENAME TO flyway_schema_history; the dropped tables and columns only come
-- back from the step-2 backup (pg_restore).
-- =============================================================================

BEGIN;

-- Removed with the dead-code cleanup: nothing read these.
DROP TABLE IF EXISTS ai_analysis_trace;
DROP TABLE IF EXISTS food_gi_staging;
ALTER TABLE clinical_knowledge_chunk DROP COLUMN IF EXISTS insulin_type_tag;
ALTER TABLE clinical_knowledge_chunk DROP COLUMN IF EXISTS risk_class;

-- Keep the old history under another name: the new build starts without one.
ALTER TABLE flyway_schema_history RENAME TO flyway_schema_history_pre_rebaseline;

COMMIT;
