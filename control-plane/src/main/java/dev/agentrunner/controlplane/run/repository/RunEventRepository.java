package dev.agentrunner.controlplane.run.repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import dev.agentrunner.controlplane.run.entity.RunEvent;
import dev.agentrunner.controlplane.run.entity.RunStage;

@Repository
public class RunEventRepository {

    private static final String RUN_EVENT_COLUMNS = "id, run_id, kind, stage, message, created_at";

    private final JdbcClient client;

    public RunEventRepository(final JdbcClient client) {
        this.client = client;
    }

    // Always STAGE_STARTED: this is the endpoint workers report their own stage progress
    // through. The "completed" and "lease_expired" kinds are written by the control plane
    // itself, in the same statement as the state change they record (RunRepository).
    public RunEvent createRunEvent(final UUID runId, final RunStage stage, final String message) {
        var sql = """
                INSERT INTO run_events (run_id, kind, stage, message)
                VALUES (:runId, 'STAGE_STARTED', :stage, :message)
                RETURNING %s
                """.formatted(RUN_EVENT_COLUMNS);

        return client.sql(sql)
                .param("runId", runId)
                .param("stage", stage.name())
                .param("message", message)
                .query(RunEvent.class)
                .single();
    }

    public Optional<RunEvent> findById(final long eventId) {
        var sql = """
                SELECT %s
                FROM run_events
                WHERE id = :id
                """.formatted(RUN_EVENT_COLUMNS);

        return client.sql(sql)
                .param("id", eventId)
                .query(RunEvent.class)
                .optional();
    }

    public List<RunEvent> findByRunId(final UUID runId) {
        var sql = """
                SELECT %s
                FROM run_events
                WHERE run_id = :runId
                ORDER BY id
                """.formatted(RUN_EVENT_COLUMNS);

        return client.sql(sql)
                .param("runId", runId)
                .query(RunEvent.class)
                .list();
    }
}
