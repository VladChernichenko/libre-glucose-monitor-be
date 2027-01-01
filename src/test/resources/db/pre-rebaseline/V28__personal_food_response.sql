-- Personal food response (switch C): learned per-user, per-catalog-food absorption factors,
-- plus one outcome row per meal note for reporting. Both tables are new.
CREATE TABLE IF NOT EXISTS user_food_response (
    user_id          UUID             NOT NULL,
    food_id          BIGINT           NOT NULL,
    absorption_model VARCHAR(16)      NOT NULL,
    speed_scale      DOUBLE PRECISION NOT NULL,
    strength_scale   DOUBLE PRECISION NOT NULL,
    clean_meals      INT              NOT NULL,
    mae_catalog      DOUBLE PRECISION,
    mae_personal     DOUBLE PRECISION,
    status           VARCHAR(16)      NOT NULL,
    updated_at       TIMESTAMP        NOT NULL,
    CONSTRAINT pk_user_food_response PRIMARY KEY (user_id, food_id),
    CONSTRAINT fk_user_food_response_user FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS meal_food_outcome (
    id                  UUID             PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id             UUID             NOT NULL,
    note_id             UUID             NOT NULL,
    meal_at             TIMESTAMP        NOT NULL,
    main_food_id        BIGINT,
    food_status         VARCHAR(16),
    personal_curve_wait BOOLEAN          NOT NULL,
    suggested_wait_min  INT,
    observed_wait_min   INT,
    wait_followed       BOOLEAN,
    peak_0_120          DOUBLE PRECISION NOT NULL,
    minutes_tight       INT              NOT NULL,
    minutes_in_range    INT              NOT NULL,
    minutes_under       INT              NOT NULL,
    cgm_coverage        DOUBLE PRECISION NOT NULL,
    recorded_at         TIMESTAMP        NOT NULL,
    CONSTRAINT fk_meal_food_outcome_user FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE,
    CONSTRAINT fk_meal_food_outcome_note FOREIGN KEY (note_id) REFERENCES notes(id) ON DELETE CASCADE,
    CONSTRAINT uq_meal_food_outcome_note UNIQUE (note_id)
);

CREATE INDEX IF NOT EXISTS idx_meal_food_outcome_user_meal_at ON meal_food_outcome(user_id, meal_at);

COMMENT ON TABLE user_food_response IS 'Learned speed/strength factors per user and catalog food; status LEARNING, NOT_BETTER or APPLIED.';
COMMENT ON TABLE meal_food_outcome IS 'One row per meal note: what happened after the meal, for reporting.';
