package dev.agentrunner.controlplane.run.repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import dev.agentrunner.controlplane.run.config.LeaseProperties;
import dev.agentrunner.controlplane.run.entity.CompletionStatus;
import dev.agentrunner.controlplane.run.entity.LeaseSweepResult;
import dev.agentrunner.controlplane.run.entity.Run;
import dev.agentrunner.controlplane.run.entity.RunStage;

@Repository
public class RunRepository {

    private static final String RUN_COLUMNS = "id, task, status, stage, attempt, worker_id, "
            + "claimed_at, lease_expires_at, finished_at, created_at, updated_at";

    private final JdbcClient client;
    private final LeaseProperties leaseProperties;

    public RunRepository(final JdbcClient client, final LeaseProperties leaseProperties) {
        this.client = client;
        this.leaseProperties = leaseProperties;
    }

    public Run createRun(final String task) {
        var sql = """
                INSERT INTO runs (task)
                VALUES (:task)
                RETURNING %s
                """.formatted(RUN_COLUMNS);

        return client.sql(sql)
                .param("task", task)
                .query(Run.class)
                .single();
    }

    public Optional<Run> findById(final UUID runId) {
        var sql = """
                SELECT %s
                FROM runs
                WHERE id = :id
                """.formatted(RUN_COLUMNS);

        return client.sql(sql)
                .param("id", runId)
                .query(Run.class)
                .optional();
    }

    public Optional<Run> claimNext(final String workerId) {
        var sql = """
                UPDATE runs
                SET status = 'RUNNING',
                    worker_id = :workerId,
                    claimed_at = now(),
                    lease_expires_at = now() + (:leaseSeconds * interval '1 second'),
                    attempt = attempt + 1,
                    updated_at = now()
                WHERE id = (
                    SELECT id
                    FROM runs
                    WHERE status = 'QUEUED'
                    ORDER BY created_at
                    LIMIT 1
                    FOR UPDATE SKIP LOCKED
                )
                RETURNING %s
                """.formatted(RUN_COLUMNS);

        return client.sql(sql)
                .param("workerId", workerId)
                .param("leaseSeconds", leaseProperties.duration().toSeconds())
                .query(Run.class)
                .optional();
    }

    public boolean existsById(final UUID runId) {
        var sql = """
                SELECT EXISTS (
                    SELECT 1
                    FROM runs
                    WHERE id = :id
                )
                """;

        return client.sql(sql)
                .param("id", runId)
                .query(Boolean.class)
                .single();
    }

    public int updateStage(final UUID runId, final String workerId, final int attempt,
            final RunStage stage) {
        var sql = """
                UPDATE runs
                SET stage = :stage,
                    updated_at = now()
                WHERE id = :runId
                    AND worker_id = :workerId
                    AND attempt = :attempt
                    AND status = 'RUNNING'
                """;

        return client.sql(sql)
                .param("stage", stage.name())
                .param("runId", runId)
                .param("workerId", workerId)
                .param("attempt", attempt)
                .update();
    }

    public Optional<Run> heartbeat(final UUID runId, final String workerId, final int attempt) {
        var sql = """
                UPDATE runs
                SET lease_expires_at = now() + (:leaseSeconds * interval '1 second'),
                    updated_at = now()
                WHERE id = :runId
                    AND worker_id = :workerId
                    AND attempt = :attempt
                    AND status = 'RUNNING'
                RETURNING %s
                """.formatted(RUN_COLUMNS);

        return client.sql(sql)
                .param("leaseSeconds", leaseProperties.duration().toSeconds())
                .param("runId", runId)
                .param("workerId", workerId)
                .param("attempt", attempt)
                .query(Run.class)
                .optional();
    }

    // One UPDATE so the ownership check and the write stay atomic; the CTE's INSERT writes the
    // "completed" event in the same statement, so there is no window where one exists without
    // the other.
    public Optional<Run> complete(final UUID runId, final String workerId, final int attempt,
            final CompletionStatus status) {
        var sql = """
                WITH completed AS (
                    UPDATE runs
                    SET status = :status::run_status,
                        finished_at = now(),
                        updated_at = now()
                    WHERE id = :runId
                        AND worker_id = :workerId
                        AND attempt = :attempt
                        AND status = 'RUNNING'
                    RETURNING %s
                ),
                logged AS (
                    INSERT INTO run_events (run_id, kind, stage, message)
                    SELECT id, 'COMPLETED', NULL, NULL
                    FROM completed
                    RETURNING run_id
                )
                SELECT * FROM completed
                """.formatted(RUN_COLUMNS);

        return client.sql(sql)
                .param("status", status.name())
                .param("runId", runId)
                .param("workerId", workerId)
                .param("attempt", attempt)
                .query(Run.class)
                .optional();
    }

    // The sweep's own SELECT ... FOR UPDATE SKIP LOCKED means two control planes never grab the
    // same lapsed run; attempt < maxAttempts decides requeue vs. fail per row in one statement,
    // and the CTE's INSERT writes each run's "lease_expired" event alongside the UPDATE.
    public List<LeaseSweepResult> sweepExpiredLeases() {
        var sql = """
                WITH expired AS (
                    UPDATE runs
                    SET status = CASE WHEN attempt < :maxAttempts
                            THEN 'QUEUED'::run_status ELSE 'FAILED'::run_status END,
                        worker_id = CASE WHEN attempt < :maxAttempts THEN NULL ELSE worker_id END,
                        claimed_at = CASE WHEN attempt < :maxAttempts THEN NULL ELSE claimed_at END,
                        lease_expires_at = CASE WHEN attempt < :maxAttempts
                            THEN NULL ELSE lease_expires_at END,
                        stage = CASE WHEN attempt < :maxAttempts THEN NULL ELSE stage END,
                        finished_at = CASE WHEN attempt < :maxAttempts
                            THEN finished_at ELSE now() END,
                        updated_at = now()
                    WHERE id IN (
                        SELECT id
                        FROM runs
                        WHERE status = 'RUNNING'
                            AND lease_expires_at < now()
                        FOR UPDATE SKIP LOCKED
                    )
                    RETURNING id, status
                ),
                logged AS (
                    INSERT INTO run_events (run_id, kind, stage, message)
                    SELECT id, 'LEASE_EXPIRED', NULL, NULL
                    FROM expired
                    RETURNING run_id
                )
                SELECT id, status FROM expired
                """;

        return client.sql(sql)
                .param("maxAttempts", leaseProperties.maxAttempts())
                .query(LeaseSweepResult.class)
                .list();
    }
}
