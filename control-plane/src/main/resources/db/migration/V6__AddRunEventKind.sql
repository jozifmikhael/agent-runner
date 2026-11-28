CREATE TYPE run_event_kind AS ENUM ('STAGE_STARTED', 'COMPLETED', 'LEASE_EXPIRED');

ALTER TABLE run_events
    ADD COLUMN kind run_event_kind;

-- Every existing event was a worker reporting a stage; completed/lease_expired start now.
UPDATE run_events
SET kind = 'STAGE_STARTED';

ALTER TABLE run_events
    ALTER COLUMN kind SET NOT NULL;

ALTER TABLE run_events
    ALTER COLUMN stage DROP NOT NULL;
