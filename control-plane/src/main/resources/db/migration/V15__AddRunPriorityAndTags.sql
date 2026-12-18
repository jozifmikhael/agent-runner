-- Declaration order is the sort order: the claim takes the highest priority first.
CREATE TYPE run_priority AS ENUM ('LOW', 'NORMAL', 'HIGH');

-- tags_at_most_ten mirrors TextLimits.MAX_TAGS.
ALTER TABLE runs
    ADD COLUMN priority run_priority NOT NULL DEFAULT 'NORMAL',
    ADD COLUMN tags text[] NOT NULL DEFAULT '{}'
        CONSTRAINT tags_at_most_ten CHECK (cardinality(tags) <= 10);

-- Serves claimNext's ORDER BY priority DESC, created_at; it replaces idx_runs_queued_created_at.
-- countQueued is served by idx_runs_status_created_at_id (V12).
CREATE INDEX idx_runs_queued_priority_created_at ON runs (priority DESC, created_at)
    WHERE status = 'QUEUED';
DROP INDEX idx_runs_queued_created_at;

-- Serves GET /runs?tag=...
CREATE INDEX idx_runs_tags ON runs USING gin (tags);
