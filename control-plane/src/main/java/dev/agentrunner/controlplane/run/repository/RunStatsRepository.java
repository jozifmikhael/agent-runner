package dev.agentrunner.controlplane.run.repository;

import java.time.Instant;
import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import dev.agentrunner.controlplane.run.entity.QueueCounts;
import dev.agentrunner.controlplane.run.entity.StageTiming;
import dev.agentrunner.controlplane.run.entity.StatsBucket;
import dev.agentrunner.controlplane.run.entity.TokenTotals;

@Repository
public class RunStatsRepository {

    // The first hour of the window. Truncated in UTC, so the session time zone never moves a
    // bucket, and written inline in each WHERE so the planner can estimate the index range.
    private static final String WINDOW_START = "date_trunc('hour', now(), 'UTC') "
            + "- (:hours - 1) * interval '1 hour'";

    private final JdbcClient client;

    public RunStatsRepository(final JdbcClient client) {
        this.client = client;
    }

    // Compiling the 7-day stage query takes longer than running it, on every dashboard poll. LOCAL,
    // so the pooled connection gets its setting back when the transaction ends.
    public void disableJitForTransaction() {
        client.sql("SET LOCAL jit = off").update();
    }

    // now() is the transaction start, so it matches the window of every query beside it.
    public Instant now() {
        return client.sql("SELECT now()")
                .query(Instant.class)
                .single();
    }

    public QueueCounts countQueue() {
        var sql = """
                SELECT count(*) FILTER (WHERE status = 'QUEUED') AS queued,
                    count(*) FILTER (WHERE status = 'RUNNING') AS running,
                    count(*) FILTER (WHERE status = 'AWAITING_APPROVAL') AS awaiting_approval
                FROM runs
                WHERE status IN ('QUEUED', 'RUNNING', 'AWAITING_APPROVAL')
                """;

        return client.sql(sql)
                .query(QueueCounts.class)
                .single();
    }

    public List<StatsBucket> findBuckets(final int hours) {
        var sql = """
                WITH hour_starts AS (
                    SELECT %1$s + n * interval '1 hour' AS hour_start
                    FROM generate_series(0, :hours - 1) AS n
                ), submitted AS (
                    SELECT date_trunc('hour', created_at, 'UTC') AS hour_start,
                        count(*) AS submitted
                    FROM runs
                    WHERE created_at >= %1$s
                    GROUP BY 1
                ), finished AS (
                    SELECT date_trunc('hour', finished_at, 'UTC') AS hour_start,
                        count(*) FILTER (WHERE status = 'SUCCEEDED') AS succeeded,
                        count(*) FILTER (WHERE status = 'FAILED') AS failed,
                        count(*) FILTER (WHERE status = 'CANCELLED') AS cancelled
                    FROM runs
                    WHERE finished_at >= %1$s
                    GROUP BY 1
                ), held AS (
                    SELECT date_trunc('hour', created_at, 'UTC') AS hour_start, count(*) AS held
                    FROM run_events
                    WHERE kind = 'GATE_HELD'
                        AND created_at >= %1$s
                    GROUP BY 1
                )
                SELECT hour_start, coalesce(submitted, 0) AS submitted,
                    coalesce(succeeded, 0) AS succeeded, coalesce(failed, 0) AS failed,
                    coalesce(cancelled, 0) AS cancelled, coalesce(held, 0) AS held
                FROM hour_starts
                LEFT JOIN submitted USING (hour_start)
                LEFT JOIN finished USING (hour_start)
                LEFT JOIN held USING (hour_start)
                ORDER BY hour_start
                """.formatted(WINDOW_START);

        return client.sql(sql)
                .param("hours", hours)
                .query(StatsBucket.class)
                .list();
    }

    // A lease can expire mid-stage and the stage then repeats in a later attempt, so a completion
    // is only ever paired with a start of its own attempt. Events from before V14 have none.
    public List<StageTiming> findStageTimings(final int hours) {
        var sql = """
                SELECT stage, count(*) AS count, round(avg(millis))::bigint AS avg_millis,
                    round(percentile_cont(0.95) WITHIN GROUP (ORDER BY millis))::bigint
                        AS p95_millis
                FROM (
                    SELECT completed.stage,
                        extract(epoch FROM completed.created_at - started.created_at) * 1000
                            AS millis
                    FROM run_events completed
                    CROSS JOIN LATERAL (
                        SELECT created_at
                        FROM run_events
                        WHERE run_id = completed.run_id
                            AND stage = completed.stage
                            AND attempt = completed.attempt
                            AND kind = 'STAGE_STARTED'
                            AND created_at <= completed.created_at
                        ORDER BY created_at DESC, id DESC
                        LIMIT 1) started
                    WHERE completed.kind = 'STAGE_COMPLETED'
                        AND completed.created_at >= %s
                ) timed
                GROUP BY stage
                """.formatted(WINDOW_START);

        return client.sql(sql)
                .param("hours", hours)
                .query(StageTiming.class)
                .list();
    }

    // A completion without usage is left out, so a run that reported none cannot lower the average.
    public TokenTotals sumTokens(final int hours) {
        var sql = """
                SELECT coalesce(sum(input_tokens), 0)::bigint AS input_tokens,
                    coalesce(sum(output_tokens), 0)::bigint AS output_tokens,
                    coalesce(sum(cache_read_input_tokens), 0)::bigint AS cache_read_input_tokens,
                    coalesce(sum(cache_creation_input_tokens), 0)::bigint
                        AS cache_creation_input_tokens,
                    count(DISTINCT run_id) AS runs_with_usage
                FROM run_events
                WHERE kind = 'STAGE_COMPLETED'
                    AND model IS NOT NULL
                    AND created_at >= %s
                """.formatted(WINDOW_START);

        return client.sql(sql)
                .param("hours", hours)
                .query(TokenTotals.class)
                .single();
    }
}
