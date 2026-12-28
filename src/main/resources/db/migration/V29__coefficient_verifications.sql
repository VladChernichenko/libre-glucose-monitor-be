-- Verification of accepted coefficients: the set before and after the change, and what the forecast
-- comparison found. New table.
CREATE TABLE IF NOT EXISTS coefficient_verifications (
    id                      UUID             PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id                 UUID             NOT NULL,
    accepted_at             TIMESTAMP        NOT NULL,
    verified_until          TIMESTAMP,
    closed_at               TIMESTAMP,
    previous_isf_breakfast  DOUBLE PRECISION,
    previous_isf_lunch      DOUBLE PRECISION,
    previous_isf_dinner     DOUBLE PRECISION,
    previous_isf_night      DOUBLE PRECISION,
    previous_csf_breakfast  DOUBLE PRECISION,
    previous_csf_lunch      DOUBLE PRECISION,
    previous_csf_dinner     DOUBLE PRECISION,
    previous_csf_night      DOUBLE PRECISION,
    applied_isf_breakfast   DOUBLE PRECISION,
    applied_isf_lunch       DOUBLE PRECISION,
    applied_isf_dinner      DOUBLE PRECISION,
    applied_isf_night       DOUBLE PRECISION,
    applied_csf_breakfast   DOUBLE PRECISION,
    applied_csf_lunch       DOUBLE PRECISION,
    applied_csf_dinner      DOUBLE PRECISION,
    applied_csf_night       DOUBLE PRECISION,
    status                  VARCHAR(20)      NOT NULL,
    verdict                 VARCHAR(20),
    hypo_triggered          BOOLEAN          NOT NULL DEFAULT FALSE,
    compared_pairs          INTEGER,
    hypo_before             INTEGER,
    hypo_after              INTEGER,
    error_old_mmol          DOUBLE PRECISION,
    error_new_mmol          DOUBLE PRECISION,
    CONSTRAINT fk_coefficient_verifications_user FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_coefficient_verifications_one_open
    ON coefficient_verifications(user_id) WHERE status IN ('RUNNING', 'AWAITING_DECISION');

CREATE INDEX IF NOT EXISTS idx_coefficient_verifications_user_accepted
    ON coefficient_verifications(user_id, accepted_at);
CREATE INDEX IF NOT EXISTS idx_coefficient_verifications_status ON coefficient_verifications(status);
