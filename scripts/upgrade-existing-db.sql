-- =============================================================================
-- One-off upgrade of an existing database to this build's schema.
--
-- Why: migrations are edited in place when they own the table (project rule:
-- edit the migration that owns the table), and Flyway never re-runs them. So an
-- existing database lacks what V1/V4/V5/V6 gained and still has what they lost;
-- `flyway repair` alone only rewrites checksums, Hibernate `ddl-auto: validate`
-- then refuses to start, and V16 needs pgvector.
--
-- Applies to a database at:
--   * V12 - created from old main (before feat/assistant-chat). After this
--           script, V13 drops experiments, experiment_readings,
--           verification_events and verification_summary IRREVERSIBLY.
--   * V22 - main before the per-meal-window carb ratio: has the single
--           user_settings.grams_per_unit and the legacy carb_ratio.
--   * V23 - main after PR #40 (feat/carb-ratio-meal-windows, first part): has
--           the four window columns and still grams_per_unit and carb_ratio.
--   * V28 - a database before the carb coefficient (grams_per_unit_* window
--           columns, no grams_per_unit, no carb_ratio).
-- user_settings: each unset meal-window ratio takes grams_per_unit (from V12,
-- where there is none, it is derived once as 10 * isf / carb_ratio); then the
-- script DROPS grams_per_unit and carb_ratio. Finally every window ratio is converted into the
-- carb coefficient csf_* (mmol/L per 10 g, 10 * isf / ratio) and grams_per_unit_* are DROPPED.
--
-- Builds before this change read grams_per_unit, grams_per_unit_* and carb_ratio. Running this
-- script under a live older build breaks its settings loads, and after
-- `flyway repair` an older jar cannot start (V1 checksum). Never run it while an
-- older build serves traffic.
--
-- PRODUCTION ORDER (do not skip or reorder):
--   1. Pause auto-deploy, or stop the service, so no older build is running.
--   2. BACK UP the database:  pg_dump.
--   3. Run this script:       psql -v ON_ERROR_STOP=1 -d <db> -f scripts/upgrade-existing-db.sql
--      (the server must have the pgvector extension available; the role must be
--      allowed to CREATE EXTENSION).
--   4. flyway repair          (accepts the new checksums of the edited V1, V4, V5, V6).
--   5. Deploy or start this build. Flyway applies any pending migration (V13-V28
--      from V12, V23-V28 from V22, V24-V28 from V23; nothing pending from V28), then Hibernate
--      validates.
--   6. Resume auto-deploy.
--
-- ROLLBACK: restore the step-2 backup and redeploy the previous build. The
-- dropped columns cannot be recovered any other way.
--
-- Idempotent: safe to run more than once. Covered by ExistingDbUpgradeIT.
-- =============================================================================

BEGIN;

CREATE EXTENSION IF NOT EXISTS vector;

-- users: inactivity flag for the CGM sync lanes (V1 on this branch). Existing users start active,
-- with "now" as their last activity, so nobody is dropped from sync by the upgrade itself.
ALTER TABLE users
    ADD COLUMN IF NOT EXISTS is_active        BOOLEAN     NOT NULL DEFAULT TRUE,
    ADD COLUMN IF NOT EXISTS last_activity_at TIMESTAMPTZ NOT NULL DEFAULT NOW();

-- user_data_source_config: LibreLinkUp rejected the stored credentials (V1 on this branch).
ALTER TABLE user_data_source_config
    ADD COLUMN IF NOT EXISTS libre_credentials_rejected_at TIMESTAMPTZ;

-- user_settings: correction target and rescue carbs (V1 on this branch).
ALTER TABLE user_settings
    ADD COLUMN IF NOT EXISTS target_glucose_mmol DOUBLE PRECISION NOT NULL DEFAULT 5.55,
    ADD COLUMN IF NOT EXISTS rescue_carbs_g      INTEGER          NOT NULL DEFAULT 15;

-- user_settings: the insulin-to-carb ratio, grams of carbohydrate per unit, one per meal window
-- (V1 on this branch). The single grams_per_unit they replace is dropped, and so is the legacy
-- carb_ratio (mmol/L per 10 g), which nothing reads any more.
--   * Deployed at V22 (has grams_per_unit): each unset window takes grams_per_unit, then the
--     column goes, and its CHECK with it.
--   * Older, from main's V12 (neither grams_per_unit nor the windows): each window is derived once
--     as 10 * isf / carb_ratio, the ICR that produces the same rise as (grams / 10) * carb_ratio,
--     before carb_ratio is dropped.
-- A ratio outside 3-30 is neither copied nor derived: that window stays NULL (no ratio, dosing
-- refused) and has to be typed in. A second run finds the windows and neither old column, and
-- changes nothing.
DO $$
DECLARE
    has_single     BOOLEAN := EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = current_schema() AND table_name = 'user_settings'
          AND column_name = 'grams_per_unit');
    has_windows    BOOLEAN := EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = current_schema() AND table_name = 'user_settings'
          AND column_name = 'grams_per_unit_breakfast');
    has_carb_ratio BOOLEAN := EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = current_schema() AND table_name = 'user_settings'
          AND column_name = 'carb_ratio');
BEGIN
    -- Already converted to the carb coefficient (see below): the ratio columns must not come back.
    IF NOT (has_single OR has_windows OR has_carb_ratio) AND EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = current_schema() AND table_name = 'user_settings'
          AND column_name = 'csf_breakfast') THEN
        RETURN;
    END IF;

    ALTER TABLE user_settings
        ADD COLUMN IF NOT EXISTS grams_per_unit_breakfast DOUBLE PRECISION,
        ADD COLUMN IF NOT EXISTS grams_per_unit_lunch     DOUBLE PRECISION,
        ADD COLUMN IF NOT EXISTS grams_per_unit_dinner    DOUBLE PRECISION,
        ADD COLUMN IF NOT EXISTS grams_per_unit_night     DOUBLE PRECISION;

    IF has_single THEN
        UPDATE user_settings
        SET grams_per_unit_breakfast = COALESCE(grams_per_unit_breakfast, grams_per_unit),
            grams_per_unit_lunch     = COALESCE(grams_per_unit_lunch, grams_per_unit),
            grams_per_unit_dinner    = COALESCE(grams_per_unit_dinner, grams_per_unit),
            grams_per_unit_night     = COALESCE(grams_per_unit_night, grams_per_unit)
        WHERE grams_per_unit BETWEEN 3 AND 30;
        ALTER TABLE user_settings DROP COLUMN IF EXISTS grams_per_unit;
    ELSIF NOT has_windows AND has_carb_ratio THEN
        UPDATE user_settings
        SET grams_per_unit_breakfast = COALESCE(grams_per_unit_breakfast, 10.0 * isf / carb_ratio),
            grams_per_unit_lunch     = COALESCE(grams_per_unit_lunch, 10.0 * isf / carb_ratio),
            grams_per_unit_dinner    = COALESCE(grams_per_unit_dinner, 10.0 * isf / carb_ratio),
            grams_per_unit_night     = COALESCE(grams_per_unit_night, 10.0 * isf / carb_ratio)
        WHERE isf > 0 AND carb_ratio > 0
          AND (10.0 * isf / carb_ratio) BETWEEN 3 AND 30;
    END IF;

    -- Its CHECK (chk_user_settings_carb_ratio_positive) goes with it.
    ALTER TABLE user_settings DROP COLUMN IF EXISTS carb_ratio;
END $$;

DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = current_schema() AND table_name = 'user_settings'
          AND column_name = 'grams_per_unit_breakfast'
    ) AND NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'chk_user_settings_gpu_breakfast'
          AND conrelid = 'user_settings'::regclass
    ) THEN
        ALTER TABLE user_settings
            ADD CONSTRAINT chk_user_settings_gpu_breakfast
            CHECK (grams_per_unit_breakfast IS NULL OR (grams_per_unit_breakfast >= 3 AND grams_per_unit_breakfast <= 30));
    END IF;
END $$;

DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = current_schema() AND table_name = 'user_settings'
          AND column_name = 'grams_per_unit_lunch'
    ) AND NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'chk_user_settings_gpu_lunch'
          AND conrelid = 'user_settings'::regclass
    ) THEN
        ALTER TABLE user_settings
            ADD CONSTRAINT chk_user_settings_gpu_lunch
            CHECK (grams_per_unit_lunch IS NULL OR (grams_per_unit_lunch >= 3 AND grams_per_unit_lunch <= 30));
    END IF;
END $$;

DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = current_schema() AND table_name = 'user_settings'
          AND column_name = 'grams_per_unit_dinner'
    ) AND NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'chk_user_settings_gpu_dinner'
          AND conrelid = 'user_settings'::regclass
    ) THEN
        ALTER TABLE user_settings
            ADD CONSTRAINT chk_user_settings_gpu_dinner
            CHECK (grams_per_unit_dinner IS NULL OR (grams_per_unit_dinner >= 3 AND grams_per_unit_dinner <= 30));
    END IF;
END $$;

DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = current_schema() AND table_name = 'user_settings'
          AND column_name = 'grams_per_unit_night'
    ) AND NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'chk_user_settings_gpu_night'
          AND conrelid = 'user_settings'::regclass
    ) THEN
        ALTER TABLE user_settings
            ADD CONSTRAINT chk_user_settings_gpu_night
            CHECK (grams_per_unit_night IS NULL OR (grams_per_unit_night >= 3 AND grams_per_unit_night <= 30));
    END IF;
END $$;

-- user_settings: the carb coefficient per meal window (V1 on this branch), mmol/L rise per 10 g of
-- carbohydrate without insulin. It replaces the per-window ratio grams_per_unit_*, which is now
-- calculated: 10 * window ISF / coefficient. Converted once as csf = 10 * coalesce(isf_w, isf) /
-- grams_per_unit_w, rounded to 4 decimals (so a ratio of 3 or 30 round-trips inside 3-30); an unset ratio (or no usable ISF) stays NULL (no
-- coefficient, dosing refused). A result outside 0.2-10 is set to NULL, not kept, so the CHECKs
-- below can be added (a NOTICE names the user and window); the window then has to be typed in
-- again. Only after the conversion do the csf_* columns get DEFAULT 2.0 (for later inserts), so
-- the default never fills an existing row. A second run finds no
-- grams_per_unit_* column and changes nothing.
DO $$
BEGIN
    ALTER TABLE user_settings
        ADD COLUMN IF NOT EXISTS csf_breakfast DOUBLE PRECISION,
        ADD COLUMN IF NOT EXISTS csf_lunch     DOUBLE PRECISION,
        ADD COLUMN IF NOT EXISTS csf_dinner    DOUBLE PRECISION,
        ADD COLUMN IF NOT EXISTS csf_night     DOUBLE PRECISION;

    IF EXISTS (SELECT 1 FROM information_schema.columns
               WHERE table_schema = current_schema() AND table_name = 'user_settings'
                 AND column_name = 'grams_per_unit_breakfast') THEN
        UPDATE user_settings SET
            csf_breakfast = round((10 * coalesce(isf_breakfast, isf) / NULLIF(grams_per_unit_breakfast, 0))::numeric, 4),
            csf_lunch     = round((10 * coalesce(isf_lunch,     isf) / NULLIF(grams_per_unit_lunch, 0))::numeric, 4),
            csf_dinner    = round((10 * coalesce(isf_dinner,    isf) / NULLIF(grams_per_unit_dinner, 0))::numeric, 4),
            csf_night     = round((10 * coalesce(isf_night,     isf) / NULLIF(grams_per_unit_night, 0))::numeric, 4);
        -- the window ratios' CHECKs (chk_user_settings_gpu_*) go with their columns
        ALTER TABLE user_settings
            DROP COLUMN grams_per_unit_breakfast, DROP COLUMN grams_per_unit_lunch,
            DROP COLUMN grams_per_unit_dinner,    DROP COLUMN grams_per_unit_night;
    END IF;

    DECLARE r RECORD;
    BEGIN
        FOR r IN SELECT user_id, csf_breakfast, csf_lunch, csf_dinner, csf_night FROM user_settings
                 WHERE csf_breakfast NOT BETWEEN 0.2 AND 10 OR csf_lunch NOT BETWEEN 0.2 AND 10
                    OR csf_dinner NOT BETWEEN 0.2 AND 10 OR csf_night NOT BETWEEN 0.2 AND 10 LOOP
            IF r.csf_breakfast NOT BETWEEN 0.2 AND 10 THEN
                RAISE NOTICE 'csf out of range, set to NULL: user_id=% window=BREAKFAST value=%', r.user_id, r.csf_breakfast; END IF;
            IF r.csf_lunch NOT BETWEEN 0.2 AND 10 THEN
                RAISE NOTICE 'csf out of range, set to NULL: user_id=% window=LUNCH value=%', r.user_id, r.csf_lunch; END IF;
            IF r.csf_dinner NOT BETWEEN 0.2 AND 10 THEN
                RAISE NOTICE 'csf out of range, set to NULL: user_id=% window=DINNER value=%', r.user_id, r.csf_dinner; END IF;
            IF r.csf_night NOT BETWEEN 0.2 AND 10 THEN
                RAISE NOTICE 'csf out of range, set to NULL: user_id=% window=NIGHT value=%', r.user_id, r.csf_night; END IF;
        END LOOP;
    END;

    UPDATE user_settings SET
        csf_breakfast = CASE WHEN csf_breakfast BETWEEN 0.2 AND 10 THEN csf_breakfast END,
        csf_lunch     = CASE WHEN csf_lunch     BETWEEN 0.2 AND 10 THEN csf_lunch     END,
        csf_dinner    = CASE WHEN csf_dinner    BETWEEN 0.2 AND 10 THEN csf_dinner    END,
        csf_night     = CASE WHEN csf_night     BETWEEN 0.2 AND 10 THEN csf_night     END
    WHERE csf_breakfast NOT BETWEEN 0.2 AND 10 OR csf_lunch NOT BETWEEN 0.2 AND 10
       OR csf_dinner NOT BETWEEN 0.2 AND 10 OR csf_night NOT BETWEEN 0.2 AND 10;

    ALTER TABLE user_settings
        ALTER COLUMN csf_breakfast SET DEFAULT 2.0,
        ALTER COLUMN csf_lunch     SET DEFAULT 2.0,
        ALTER COLUMN csf_dinner    SET DEFAULT 2.0,
        ALTER COLUMN csf_night     SET DEFAULT 2.0;
END $$;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'chk_user_settings_csf_breakfast'
          AND conrelid = 'user_settings'::regclass
    ) THEN
        ALTER TABLE user_settings
            ADD CONSTRAINT chk_user_settings_csf_breakfast
            CHECK (csf_breakfast IS NULL OR (csf_breakfast >= 0.2 AND csf_breakfast <= 10));
    END IF;
END $$;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'chk_user_settings_csf_lunch'
          AND conrelid = 'user_settings'::regclass
    ) THEN
        ALTER TABLE user_settings
            ADD CONSTRAINT chk_user_settings_csf_lunch
            CHECK (csf_lunch IS NULL OR (csf_lunch >= 0.2 AND csf_lunch <= 10));
    END IF;
END $$;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'chk_user_settings_csf_dinner'
          AND conrelid = 'user_settings'::regclass
    ) THEN
        ALTER TABLE user_settings
            ADD CONSTRAINT chk_user_settings_csf_dinner
            CHECK (csf_dinner IS NULL OR (csf_dinner >= 0.2 AND csf_dinner <= 10));
    END IF;
END $$;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'chk_user_settings_csf_night'
          AND conrelid = 'user_settings'::regclass
    ) THEN
        ALTER TABLE user_settings
            ADD CONSTRAINT chk_user_settings_csf_night
            CHECK (csf_night IS NULL OR (csf_night >= 0.2 AND csf_night <= 10));
    END IF;
END $$;

-- notes: assistant chat carb band, context tags and originating chat message (V1 on this branch)
ALTER TABLE notes
    ADD COLUMN IF NOT EXISTS carbs_low       DOUBLE PRECISION,
    ADD COLUMN IF NOT EXISTS carbs_high      DOUBLE PRECISION,
    ADD COLUMN IF NOT EXISTS context_tags    JSONB,
    ADD COLUMN IF NOT EXISTS chat_message_id UUID;

-- notes: which insulin each dose was (V1 on this branch)
ALTER TABLE notes
    ADD COLUMN IF NOT EXISTS insulin_code VARCHAR(32);

-- user_digital_twin: learned activity gains (V8 on this branch)
ALTER TABLE user_digital_twin
    ADD COLUMN IF NOT EXISTS activity_gain_scale         DOUBLE PRECISION NOT NULL DEFAULT 1.0,
    ADD COLUMN IF NOT EXISTS activity_tail_half_life_min DOUBLE PRECISION NOT NULL DEFAULT 120,
    ADD COLUMN IF NOT EXISTS activity_applied            BOOLEAN          NOT NULL DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS activity_samples            INTEGER          NOT NULL DEFAULT 0;

-- user_digital_twin: meal-absorption model the twin was fitted under (V8)
ALTER TABLE user_digital_twin
    ADD COLUMN IF NOT EXISTS absorption_model VARCHAR(16);

-- clinical_knowledge_chunk: clinical library columns, upsert key and vector index (V1 on this branch)
ALTER TABLE clinical_knowledge_chunk
    ADD COLUMN IF NOT EXISTS embedding     vector(1536),
    ADD COLUMN IF NOT EXISTS citation      TEXT,
    ADD COLUMN IF NOT EXISTS chunk_index   INT,
    ADD COLUMN IF NOT EXISTS source_doc_id VARCHAR(128);

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'uq_clinical_knowledge_chunk_doc_chunk'
          AND conrelid = 'clinical_knowledge_chunk'::regclass
    ) THEN
        ALTER TABLE clinical_knowledge_chunk
            ADD CONSTRAINT uq_clinical_knowledge_chunk_doc_chunk UNIQUE (source_doc_id, chunk_index);
    END IF;
END $$;

CREATE INDEX IF NOT EXISTS idx_clinical_knowledge_chunk_embedding
    ON clinical_knowledge_chunk USING hnsw (embedding vector_cosine_ops);

-- V4 on main seeded 8 internal chunks besides the disclaimer; V4 on this branch seeds only the
-- disclaimer and the library comes from the ingestion script (rows with a source_doc_id).
DELETE FROM clinical_knowledge_chunk
WHERE source_doc_id IS NULL AND title <> 'General safety disclaimer';

-- V26 food_gi.kind gained 'estimated' (LLM GI fallback). Only where food_gi exists already: older
-- databases get it from V24 (which has the wider CHECK) when the app applies the pending migrations.
DO $$
BEGIN
    IF to_regclass('food_gi') IS NOT NULL THEN
        ALTER TABLE food_gi DROP CONSTRAINT IF EXISTS food_gi_kind_check;
        ALTER TABLE food_gi ADD CONSTRAINT food_gi_kind_check
            CHECK (kind IN ('measured', 'legacy', 'borrowed', 'estimated'));
    END IF;
END $$;

COMMIT;
