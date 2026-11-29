-- Nothing in this file may use 'STAGE_COMPLETED': Postgres rejects a new enum value inside the
-- transaction that added it, so "output and usage only on stage_completed" is enforced by the API.
ALTER TYPE run_event_kind ADD VALUE 'STAGE_COMPLETED';

ALTER TABLE run_events
    ADD COLUMN output text,
    ADD COLUMN model text,
    ADD COLUMN input_tokens integer CHECK (input_tokens >= 0),
    ADD COLUMN output_tokens integer CHECK (output_tokens >= 0),
    ADD COLUMN cache_read_input_tokens integer CHECK (cache_read_input_tokens >= 0),
    ADD COLUMN cache_creation_input_tokens integer CHECK (cache_creation_input_tokens >= 0),
    ADD CONSTRAINT run_events_usage_all_or_none CHECK (
        (model IS NULL AND input_tokens IS NULL AND output_tokens IS NULL
            AND cache_read_input_tokens IS NULL AND cache_creation_input_tokens IS NULL)
        OR (model IS NOT NULL AND input_tokens IS NOT NULL AND output_tokens IS NOT NULL
            AND cache_read_input_tokens IS NOT NULL AND cache_creation_input_tokens IS NOT NULL));

ALTER TABLE runs
    ADD COLUMN result text;
