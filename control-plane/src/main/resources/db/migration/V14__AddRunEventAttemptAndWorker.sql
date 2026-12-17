ALTER TABLE run_events ADD COLUMN attempt integer CONSTRAINT run_events_attempt_positive CHECK (attempt > 0), ADD COLUMN worker_id text;
ALTER TABLE run_events ADD CONSTRAINT worker_events_are_attributed CHECK (kind NOT IN ('STAGE_STARTED','STAGE_COMPLETED','COMPLETED','GATE_HELD','LEASE_EXPIRED') OR (attempt IS NOT NULL AND worker_id IS NOT NULL)) NOT VALID;
