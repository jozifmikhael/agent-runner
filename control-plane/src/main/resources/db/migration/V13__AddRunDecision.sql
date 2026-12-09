-- Nothing in this file may use 'APPROVED' or 'REJECTED' as run_event_kind values: Postgres rejects
-- a new enum value inside the transaction that added it.
ALTER TYPE run_event_kind ADD VALUE 'APPROVED';
ALTER TYPE run_event_kind ADD VALUE 'REJECTED';

ALTER TABLE runs
    ADD COLUMN decision text
        CONSTRAINT decision_is_known CHECK (decision IN ('APPROVED', 'REJECTED')),
    ADD COLUMN decided_by text,
    ADD COLUMN decision_comment text,
    ADD COLUMN decided_at timestamptz,
    ADD CONSTRAINT decision_all_or_none CHECK (
        (decision IS NULL AND decided_by IS NULL AND decided_at IS NULL
            AND decision_comment IS NULL)
        OR (decision IS NOT NULL AND decided_by IS NOT NULL AND decided_at IS NOT NULL)),
    ADD CONSTRAINT decision_matches_status CHECK (
        decision IS NULL
        OR (decision = 'APPROVED' AND status = 'SUCCEEDED' AND evaluation_passed IS NOT NULL)
        OR (decision = 'REJECTED' AND status = 'FAILED' AND evaluation_passed IS NOT NULL));
