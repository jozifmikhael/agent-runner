CREATE INDEX idx_runs_queued_created_at ON runs (created_at) WHERE status = 'QUEUED';
