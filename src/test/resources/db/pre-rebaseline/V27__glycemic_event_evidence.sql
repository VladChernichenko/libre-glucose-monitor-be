-- What a glycemic event was judged on, shown to the user: forecast vs sensor and what the forecast counted.
ALTER TABLE glycemic_events ADD COLUMN expected_mmol DOUBLE PRECISION;
ALTER TABLE glycemic_events ADD COLUMN actual_mmol DOUBLE PRECISION;
ALTER TABLE glycemic_events ADD COLUMN insulin_units DOUBLE PRECISION;
ALTER TABLE glycemic_events ADD COLUMN carbs_grams DOUBLE PRECISION;
