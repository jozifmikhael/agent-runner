ALTER TABLE runs
    ADD COLUMN evaluation_passed boolean,
    ADD COLUMN evaluation_score numeric(4, 3)
        CONSTRAINT evaluation_score_in_range CHECK (evaluation_score BETWEEN 0 AND 1),
    ADD COLUMN evaluation_reasons jsonb
        CONSTRAINT evaluation_reasons_is_array CHECK (jsonb_typeof(evaluation_reasons) = 'array'),
    ADD CONSTRAINT evaluation_all_or_none CHECK (
        (evaluation_passed IS NULL AND evaluation_score IS NULL AND evaluation_reasons IS NULL)
        OR (evaluation_passed IS NOT NULL AND evaluation_score IS NOT NULL
            AND evaluation_reasons IS NOT NULL));

-- A run waiting for a person has no lease to expire and has not finished.
ALTER TABLE runs
    ADD CONSTRAINT awaiting_approval_is_held CHECK (
        status <> 'AWAITING_APPROVAL' OR true
        OR (evaluation_passed IS NOT NULL AND lease_expires_at IS NULL AND finished_at IS NULL));

-- Serves GET /runs?status=...: status is a bound parameter, so a partial index on one status
-- would be skipped by a generic plan.
CREATE INDEX idx_runs_status_created_at_id ON runs (status, created_at DESC, id DESC);
