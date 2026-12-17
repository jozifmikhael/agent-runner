package dev.agentrunner.controlplane.run.repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import dev.agentrunner.controlplane.run.entity.NewStageEvent;
import dev.agentrunner.controlplane.run.entity.RunEvent;
import dev.agentrunner.controlplane.run.entity.RunUsageTotals;

@Repository
public class RunEventRepository {

    private static final String RUN_EVENT_COLUMNS = "id, run_id, kind, stage, message, output, model, "
            + "input_tokens, output_tokens, cache_read_input_tokens, cache_creation_input_tokens, "
            + "attempt, worker_id, created_at";

    // The stream never carries output, so it is not read for it: up to 100k characters per event
    // would be loaded only to be dropped. The record still maps an output column, hence NULL.
    private static final String RUN_EVENT_STREAM_COLUMNS = "id, run_id, kind, stage, message, "
            + "NULL AS output, model, input_tokens, output_tokens, cache_read_input_tokens, "
            + "cache_creation_input_tokens, attempt, worker_id, created_at";

    private final JdbcClient client;

    public RunEventRepository(final JdbcClient client) {
        this.client = client;
    }

    // Only the worker-reportable kinds reach here (WorkerEventKind); "completed" and
    // "lease_expired" are written by the control plane itself, in the same statement as the
    // state change they record (RunRepository).
    public RunEvent createRunEvent(final UUID runId, final String workerId, final int attempt,
            final NewStageEvent event) {
        var sql = """
                INSERT INTO run_events (run_id, kind, stage, message, output, model, attempt,
                    worker_id, input_tokens, output_tokens, cache_read_input_tokens,
                    cache_creation_input_tokens)
                VALUES (:runId, :kind::run_event_kind, :stage, :message, :output, :model, :attempt,
                    :workerId, :inputTokens, :outputTokens, :cacheReadInputTokens, :cacheCreationInputTokens)
                RETURNING %s
                """.formatted(RUN_EVENT_COLUMNS);
        var usage = event.usage();

        return client.sql(sql)
                .param("runId", runId)
                .param("kind", event.kind().eventKind().name())
                .param("stage", event.stage().name())
                .param("message", event.message())
                .param("output", event.output())
                .param("model", usage == null ? null : usage.model())
                .param("attempt", attempt)
                .param("workerId", workerId)
                .param("inputTokens", usage == null ? null : usage.inputTokens())
                .param("outputTokens", usage == null ? null : usage.outputTokens())
                .param("cacheReadInputTokens", usage == null ? null : usage.cacheReadInputTokens())
                .param("cacheCreationInputTokens",
                        usage == null ? null : usage.cacheCreationInputTokens())
                .query(RunEvent.class)
                .single();
    }

    // Null when no event of the run carries usage, so "no usage" is not reported as zero.
    public Optional<RunUsageTotals> sumUsageByRunId(final UUID runId) {
        var sql = """
                SELECT SUM(input_tokens) AS input_tokens,
                    SUM(output_tokens) AS output_tokens,
                    SUM(cache_read_input_tokens) AS cache_read_input_tokens,
                    SUM(cache_creation_input_tokens) AS cache_creation_input_tokens
                FROM run_events
                WHERE run_id = :runId
                    AND model IS NOT NULL
                HAVING COUNT(*) > 0
                """;

        return client.sql(sql)
                .param("runId", runId)
                .query(RunUsageTotals.class)
                .optional();
    }

    // Without output, for the stream (RUN_EVENT_STREAM_COLUMNS).
    public Optional<RunEvent> findById(final long eventId) {
        var sql = """
                SELECT %s
                FROM run_events
                WHERE id = :id
                """.formatted(RUN_EVENT_STREAM_COLUMNS);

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
