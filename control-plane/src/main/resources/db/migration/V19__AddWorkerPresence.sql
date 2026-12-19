CREATE TABLE worker_presence (worker_id text PRIMARY KEY, last_seen_at timestamptz NOT NULL);
CREATE INDEX idx_run_events_worker_kind_created_at ON run_events (worker_id, kind, created_at) WHERE worker_id IS NOT NULL;
-- serves the per-worker RUNNING lookup, ordered by claim time:
CREATE INDEX idx_runs_running_worker ON runs (worker_id, claimed_at DESC) WHERE status = 'RUNNING';
