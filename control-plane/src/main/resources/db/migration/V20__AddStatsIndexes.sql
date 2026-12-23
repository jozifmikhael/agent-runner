CREATE INDEX idx_run_events_kind_created_at ON run_events (kind, created_at);
CREATE INDEX idx_runs_finished_at ON runs (finished_at) WHERE finished_at IS NOT NULL;
