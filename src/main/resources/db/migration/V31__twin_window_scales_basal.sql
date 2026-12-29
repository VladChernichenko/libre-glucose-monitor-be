-- Per-meal-window scales of the nightly twin fit, and when the user last acted on a basal
-- suggestion. New tables.
CREATE TABLE IF NOT EXISTS twin_window_scales (
    user_id     UUID             NOT NULL,
    meal_window VARCHAR(16)      NOT NULL,
    isf_scale   DOUBLE PRECISION,
    ag_scale    DOUBLE PRECISION,
    isf_events  INTEGER          NOT NULL DEFAULT 0,
    ag_events   INTEGER          NOT NULL DEFAULT 0,
    fitted_at   TIMESTAMP        NOT NULL,
    PRIMARY KEY (user_id, meal_window),
    CONSTRAINT fk_twin_window_scales_user FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS basal_suggestion_state (
    user_id        UUID      PRIMARY KEY,
    last_action_at TIMESTAMP,
    CONSTRAINT fk_basal_suggestion_state_user FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
);
