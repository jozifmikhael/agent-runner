ALTER TABLE runs
    ADD COLUMN lease_expires_at timestamptz,
    ADD COLUMN finished_at timestamptz;

-- Terminal rows predate finished_at; updated_at was last written at the same completion call.
UPDATE runs
SET finished_at = updated_at
WHERE status IN ('SUCCEEDED', 'FAILED');

-- RUNNING rows predate the lease; give them a lapsed one so the first sweep picks them up.
UPDATE runs
SET lease_expires_at = now() - interval '1 second'
WHERE status = 'RUNNING';

ALTER TABLE runs
    ADD CONSTRAINT running_requires_lease CHECK (
        status <> 'RUNNING'
        OR (worker_id IS NOT NULL AND claimed_at IS NOT NULL AND lease_expires_at IS NOT NULL)
    );

ALTER TABLE runs
    ADD CONSTRAINT queued_has_no_worker CHECK (
        status <> 'QUEUED' OR worker_id IS NULL
    );

ALTER TABLE runs
    ADD CONSTRAINT terminal_has_finished_at CHECK (
        status NOT IN ('SUCCEEDED', 'FAILED') OR finished_at IS NOT NULL
    );
