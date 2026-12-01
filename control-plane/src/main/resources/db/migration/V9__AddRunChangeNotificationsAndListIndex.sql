-- Keyset pagination compares created_at, and a NULL there would make a row unreachable by the
-- cursor. The column has always defaulted to now(); nothing wrote NULL.
ALTER TABLE runs
    ALTER COLUMN created_at SET NOT NULL;

-- Serves GET /runs: ORDER BY created_at DESC, id DESC with the keyset row comparison
-- (created_at, id) < (:createdAt, :id).
CREATE INDEX idx_runs_created_at_id ON runs (created_at DESC, id DESC);

-- Channel names must match RunNotificationListener.RUN_CHANGED_CHANNEL and
-- RUN_EVENT_APPENDED_CHANNEL. The payload is the row id; the listener reads the row itself, so
-- a payload never carries run data and never nears the 8000-byte NOTIFY limit.
CREATE FUNCTION notify_run_changed() RETURNS trigger AS $$
BEGIN
    PERFORM pg_notify('run_changed', NEW.id::text);
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_runs_notify_inserted
    AFTER INSERT ON runs
    FOR EACH ROW
    EXECUTE FUNCTION notify_run_changed();

-- Only columns the dashboard shows. A heartbeat rewrites lease_expires_at and updated_at every
-- interval for every running run; notifying on those would flood every stream client.
CREATE TRIGGER trg_runs_notify_changed
    AFTER UPDATE OF status, stage, attempt, worker_id, finished_at ON runs
    FOR EACH ROW
    WHEN (OLD.status IS DISTINCT FROM NEW.status
        OR OLD.stage IS DISTINCT FROM NEW.stage
        OR OLD.attempt IS DISTINCT FROM NEW.attempt
        OR OLD.worker_id IS DISTINCT FROM NEW.worker_id
        OR OLD.finished_at IS DISTINCT FROM NEW.finished_at)
    EXECUTE FUNCTION notify_run_changed();

CREATE FUNCTION notify_run_event_appended() RETURNS trigger AS $$
BEGIN
    PERFORM pg_notify('run_event_appended', NEW.id::text);
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_run_events_notify_appended
    AFTER INSERT ON run_events
    FOR EACH ROW
    EXECUTE FUNCTION notify_run_event_appended();
