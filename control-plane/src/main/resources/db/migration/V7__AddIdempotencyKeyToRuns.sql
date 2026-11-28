ALTER TABLE runs
    ADD COLUMN idempotency_key text,
    ADD COLUMN request_hash text;

CREATE UNIQUE INDEX uq_runs_idempotency_key ON runs (idempotency_key) WHERE idempotency_key IS NOT NULL;
