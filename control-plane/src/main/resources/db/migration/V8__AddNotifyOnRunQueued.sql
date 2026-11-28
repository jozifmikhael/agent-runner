-- The one place that signals new work: submits (INSERT) and lease-expiry requeues (UPDATE of
-- status) both land a QUEUED row, so no application code has to remember to notify. The channel
-- name must match RunQueueListener.CHANNEL.
CREATE FUNCTION notify_run_queued() RETURNS trigger AS $$
BEGIN
    PERFORM pg_notify('run_queued', '');
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_runs_notify_queued
    AFTER INSERT OR UPDATE OF status ON runs
    FOR EACH ROW
    WHEN (NEW.status = 'QUEUED')
    EXECUTE FUNCTION notify_run_queued();
