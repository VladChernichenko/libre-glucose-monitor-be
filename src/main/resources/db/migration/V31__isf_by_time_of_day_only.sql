-- ISF is set per meal window only. Windows that ran on the single ISF take its value, then it goes.
UPDATE user_settings SET
    isf_breakfast = COALESCE(isf_breakfast, isf),
    isf_lunch     = COALESCE(isf_lunch, isf),
    isf_dinner    = COALESCE(isf_dinner, isf),
    isf_night     = COALESCE(isf_night, isf);

ALTER TABLE user_settings
    ALTER COLUMN isf_breakfast SET DEFAULT 1.0, ALTER COLUMN isf_breakfast SET NOT NULL,
    ALTER COLUMN isf_lunch     SET DEFAULT 1.0, ALTER COLUMN isf_lunch     SET NOT NULL,
    ALTER COLUMN isf_dinner    SET DEFAULT 1.0, ALTER COLUMN isf_dinner    SET NOT NULL,
    ALTER COLUMN isf_night     SET DEFAULT 1.0, ALTER COLUMN isf_night     SET NOT NULL,
    DROP COLUMN isf;
