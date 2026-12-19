package dev.agentrunner.controlplane.run.repository;

import static java.time.ZoneOffset.UTC;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import dev.agentrunner.controlplane.run.entity.Completion;
import dev.agentrunner.controlplane.run.entity.Decision;
import dev.agentrunner.controlplane.run.entity.Evaluation;
import dev.agentrunner.controlplane.run.entity.LeaseSweepResult;
import dev.agentrunner.controlplane.run.entity.Run;
import dev.agentrunner.controlplane.run.entity.RunCursor;
import dev.agentrunner.controlplane.run.entity.RunDecision;
import dev.agentrunner.controlplane.run.entity.RunPriority;
import dev.agentrunner.controlplane.run.entity.RunStage;
import dev.agentrunner.controlplane.run.entity.RunStatus;

@Repository
public class RunRepository {

    private static final String RUN_COLUMNS = "id, task, status, stage, attempt, worker_id, "
            + "claimed_at, lease_expires_at, finished_at, created_at, updated_at, priority, "
            + "array_to_string(tags, ',') AS tags, retry_of";

    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {
    };

    private final JdbcClient client;
    private final JsonMapper jsonMapper;

    public RunRepository(final JdbcClient client, final JsonMapper jsonMapper) {
        this.client = client;
        this.jsonMapper = jsonMapper;
    }

    public Run createRun(final String task, final RunPriority priority,
            final List<String> tags) {
        var sql = """
                INSERT INTO runs (task, priority, tags)
                VALUES (:task, CAST(:priority AS run_priority), CAST(:tags AS text[]))
                RETURNING %s
                """.formatted(RUN_COLUMNS);

        return client.sql(sql)
                .param("task", task)
                .param("priority", priority.name())
                .param("tags", tagsArray(tags))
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

    // Keyset, never OFFSET: the row comparison walks idx_runs_created_at_id from the cursor, so a
    // deep page costs the same as the first and rows inserted meanwhile cannot shift it. Every
    // optional predicate is a fixed fragment; every value is still a bound parameter.
    public List<Run> findPage(final RunStatus status, final String tag, final String search,
            final RunCursor cursor, final int limit) {
        var predicates = new ArrayList<String>();
        if (status != null) {
            predicates.add("status = :status::run_status");
        }
        if (tag != null) {
            predicates.add("tags @> ARRAY[CAST(:tag AS text)]");
        }
        if (search != null) {
            predicates.add("task ILIKE :search");
        }
        if (cursor != null) {
            predicates.add("(created_at, id) < (:cursorCreatedAt, :cursorId)");
        }
        var where = predicates.isEmpty() ? "" : "WHERE " + String.join(" AND ", predicates);
        var sql = """
                SELECT %s
                FROM runs
                %s
                ORDER BY created_at DESC, id DESC
                LIMIT :limit
                """.formatted(RUN_COLUMNS, where);

        var statement = client.sql(sql).param("limit", limit);
        if (status != null) {
            statement = statement.param("status", status.name());
        }
        if (tag != null) {
            statement = statement.param("tag", tag);
        }
        if (search != null) {
            statement = statement.param("search", likeSubstring(search));
        }
        if (cursor != null) {
            statement = statement
                    .param("cursorCreatedAt", OffsetDateTime.ofInstant(cursor.createdAt(), UTC))
                    .param("cursorId", cursor.id());
        }

        return statement.query(Run.class).list();
    }

    // Concurrent requests with the same key must yield one row; ON CONFLICT DO NOTHING lets
    // Postgres's unique index decide the race instead of a read-then-insert check racing itself.
    public Optional<Run> insertIfAbsent(final String task, final RunPriority priority,
            final List<String> tags, final String idempotencyKey, final String requestHash) {
        var sql = """
                INSERT INTO runs (task, priority, tags, idempotency_key, request_hash)
                VALUES (:task, CAST(:priority AS run_priority), CAST(:tags AS text[]),
                    :idempotencyKey, :requestHash)
                ON CONFLICT (idempotency_key) WHERE idempotency_key IS NOT NULL DO NOTHING
                RETURNING %s
                """.formatted(RUN_COLUMNS);

        return client.sql(sql)
                .param("task", task)
                .param("priority", priority.name())
                .param("tags", tagsArray(tags))
                .param("idempotencyKey", idempotencyKey)
                .param("requestHash", requestHash)
                .query(Run.class)
                .optional();
    }

    // One statement copies the source, so the read of the source and the insert cannot disagree.
    // Zero rows means no finished source matched, or the key is already taken. Without a key both
    // bound values are null, so ON CONFLICT never fires.
    public Optional<Run> insertRetry(final UUID sourceRunId, final String idempotencyKey,
            final String requestHash) {
        var sql = """
                INSERT INTO runs (task, priority, tags, retry_of, idempotency_key, request_hash)
                SELECT task, priority, tags, id, :idempotencyKey, :requestHash
                FROM runs
                WHERE id = :sourceRunId AND status IN ('SUCCEEDED', 'FAILED', 'CANCELLED')
                ON CONFLICT (idempotency_key) WHERE idempotency_key IS NOT NULL DO NOTHING
                RETURNING %s
                """.formatted(RUN_COLUMNS);

        return client.sql(sql)
                .param("sourceRunId", sourceRunId)
                .param("idempotencyKey", idempotencyKey)
                .param("requestHash", requestHash)
                .query(Run.class)
                .optional();
    }

    // One query, not two: the run and its stored hash are both needed to decide a replay, and
    // Run alone has no column for request_hash.
    public Optional<ExistingRun> findByIdempotencyKey(final String idempotencyKey) {
        var sql = """
                SELECT %s,
                    request_hash
                FROM runs
                WHERE idempotency_key = :idempotencyKey
                """.formatted(RUN_COLUMNS);

        return client.sql(sql)
                .param("idempotencyKey", idempotencyKey)
                .query(ExistingRunRow.class)
                .optional()
                .map(ExistingRunRow::toExistingRun);
    }

    public Optional<Run> claimNext(final String workerId, final long leaseMillis) {
        var sql = """
                UPDATE runs
                SET status = 'RUNNING',
                    worker_id = :workerId,
                    claimed_at = now(),
                    lease_expires_at = now() + (:leaseMillis * interval '1 millisecond'),
                    attempt = attempt + 1,
                    updated_at = now()
                WHERE id = (
                    SELECT id
                    FROM runs
                    WHERE status = 'QUEUED'
                    ORDER BY priority DESC, created_at
                    LIMIT 1
                    FOR UPDATE SKIP LOCKED
                )
                RETURNING %s
                """.formatted(RUN_COLUMNS);

        return client.sql(sql)
                .param("workerId", workerId)
                .param("leaseMillis", leaseMillis)
                .query(Run.class)
                .optional();
    }

    // An approximate count is enough for backpressure; idx_runs_status_created_at_id serves it.
    public long countQueued() {
        var sql = """
                SELECT count(*)
                FROM runs
                WHERE status = 'QUEUED'
                """;

        return client.sql(sql)
                .query(Long.class)
                .single();
    }

    // Served by idx_runs_status_created_at_id. A status with no rows is absent, not zero.
    public Map<RunStatus, Long> countQueuedAndAwaitingApproval() {
        var sql = """
                SELECT status, count(*) AS count
                FROM runs
                WHERE status IN ('QUEUED', 'AWAITING_APPROVAL')
                GROUP BY status
                """;
        var counts = new EnumMap<RunStatus, Long>(RunStatus.class);
        client.sql(sql)
                .query((rs, rowNum) -> Map.entry(RunStatus.valueOf(rs.getString("status")),
                        rs.getLong("count")))
                .list()
                .forEach((entry) -> counts.put(entry.getKey(), entry.getValue()));

        return counts;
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

    public Optional<Run> heartbeat(final UUID runId, final String workerId, final int attempt,
            final long leaseMillis) {
        var sql = """
                UPDATE runs
                SET lease_expires_at = now() + (:leaseMillis * interval '1 millisecond'),
                    updated_at = now()
                WHERE id = :runId
                    AND worker_id = :workerId
                    AND attempt = :attempt
                    AND status = 'RUNNING'
                RETURNING %s
                """.formatted(RUN_COLUMNS);

        return client.sql(sql)
                .param("leaseMillis", leaseMillis)
                .param("runId", runId)
                .param("workerId", workerId)
                .param("attempt", attempt)
                .query(Run.class)
                .optional();
    }

    // One UPDATE so the ownership check and the write stay atomic; the CTE's INSERT writes the
    // "completed" event (and "gate_held", when the gate holds the run) in the same statement, so
    // there is no window where the state exists without its events. A held run has no lease and
    // has not finished, which awaiting_approval_is_held enforces.
    public Optional<Run> complete(final UUID runId, final String workerId, final int attempt,
            final Completion completion) {
        var sql = """
                WITH completed AS (
                    UPDATE runs
                    SET status = :status::run_status,
                        result = :result,
                        evaluation_passed = :evaluationPassed,
                        evaluation_score = :evaluationScore,
                        evaluation_reasons = CAST(:evaluationReasons AS jsonb),
                        lease_expires_at = CASE WHEN :status = 'AWAITING_APPROVAL'
                            THEN NULL ELSE lease_expires_at END,
                        finished_at = CASE WHEN :status = 'AWAITING_APPROVAL'
                            THEN NULL ELSE now() END,
                        updated_at = now()
                    WHERE id = :runId
                        AND worker_id = :workerId
                        AND attempt = :attempt
                        AND status = 'RUNNING'
                    RETURNING %s
                ),
                logged AS (
                    INSERT INTO run_events (run_id, kind, stage, message, attempt, worker_id)
                    SELECT completed.id, event.kind::run_event_kind, NULL, event.message,
                        completed.attempt, completed.worker_id
                    FROM completed
                    CROSS JOIN (VALUES (1, 'COMPLETED', :message), (2, 'GATE_HELD', :heldMessage))
                        AS event (position, kind, message)
                    WHERE event.kind = 'COMPLETED' OR completed.status = 'AWAITING_APPROVAL'
                    ORDER BY event.position
                    RETURNING run_id
                )
                SELECT * FROM completed
                """.formatted(RUN_COLUMNS);

        var evaluation = completion.evaluation();

        return client.sql(sql)
                .param("status", completion.status().name())
                .param("result", completion.result())
                .param("evaluationPassed", evaluation == null ? null : evaluation.passed())
                .param("evaluationScore", evaluation == null ? null : evaluation.score())
                .param("evaluationReasons", evaluation == null ? null
                        : jsonMapper.writeValueAsString(evaluation.reasons()))
                .param("message", completion.message())
                .param("heldMessage", completion.heldMessage())
                .param("runId", runId)
                .param("workerId", workerId)
                .param("attempt", attempt)
                .query(Run.class)
                .optional();
    }

    // Kept out of RUN_COLUMNS: up to 100,000 characters per run would ride along on every list,
    // claim and stream read.
    public Optional<String> findResultById(final UUID runId) {
        var sql = """
                SELECT result
                FROM runs
                WHERE id = :runId
                    AND result IS NOT NULL
                """;

        return client.sql(sql)
                .param("runId", runId)
                .query(String.class)
                .optional();
    }

    // Also kept out of RUN_COLUMNS: reasons can reach about 5,000 characters. A malformed stored
    // value fails loudly, because Jackson 3 exceptions are unchecked.
    public Optional<Evaluation> findEvaluationById(final UUID runId) {
        var sql = """
                SELECT evaluation_passed, evaluation_score,
                    evaluation_reasons::text AS evaluation_reasons
                FROM runs
                WHERE id = :runId
                    AND evaluation_passed IS NOT NULL
                """;

        return client.sql(sql)
                .param("runId", runId)
                .query(EvaluationRow.class)
                .optional()
                .map((row) -> new Evaluation(row.evaluationPassed(), row.evaluationScore(),
                        List.copyOf(jsonMapper.readValue(row.evaluationReasons(), STRING_LIST))));
    }

    // One UPDATE so the status check and the write are atomic; the CTE's INSERT writes the
    // "approved" or "rejected" event in the same statement. decision_matches_status backs the
    // pairing of decision and status in the database.
    public Optional<Run> decide(final UUID runId, final RunStatus status, final Decision decision,
            final String reviewer, final String comment) {
        var sql = """
                WITH decided AS (
                    UPDATE runs
                    SET status = :status::run_status,
                        decision = :decision,
                        decided_by = :reviewer,
                        decision_comment = :comment,
                        decided_at = now(),
                        finished_at = now(),
                        updated_at = now()
                    WHERE id = :runId
                        AND status = 'AWAITING_APPROVAL'
                    RETURNING %s
                ),
                logged AS (
                    INSERT INTO run_events (run_id, kind, stage, message)
                    SELECT id, :decision::run_event_kind, NULL, :reviewer
                    FROM decided
                    RETURNING run_id
                )
                SELECT * FROM decided
                """.formatted(RUN_COLUMNS);

        return client.sql(sql)
                .param("status", status.name())
                .param("decision", decision.name())
                .param("reviewer", reviewer)
                .param("comment", comment)
                .param("runId", runId)
                .query(Run.class)
                .optional();
    }

    // One statement so the status check, the write and the event are atomic. The event's attempt
    // and worker come from the row the UPDATE changed, never from an earlier read, so a claim that
    // wins the race is attributed. A QUEUED row has no worker, so its event carries neither.
    public Optional<Run> cancel(final UUID runId, final String clientName) {
        var sql = """
                WITH cancelled AS (
                    UPDATE runs
                    SET status = 'CANCELLED',
                        lease_expires_at = NULL,
                        finished_at = now(),
                        updated_at = now()
                    WHERE id = :runId
                        AND status IN ('QUEUED', 'RUNNING')
                    RETURNING %s
                ),
                logged AS (
                    INSERT INTO run_events (run_id, kind, stage, message, attempt, worker_id)
                    SELECT id, 'CANCELLED', NULL, :clientName,
                        CASE WHEN worker_id IS NULL THEN NULL ELSE attempt END, worker_id
                    FROM cancelled
                    RETURNING run_id
                )
                SELECT * FROM cancelled
                """.formatted(RUN_COLUMNS);

        return client.sql(sql)
                .param("runId", runId)
                .param("clientName", clientName)
                .query(Run.class)
                .optional();
    }

    // Kept out of RUN_COLUMNS: the comment can reach 1,000 characters per run.
    public Optional<RunDecision> findDecisionById(final UUID runId) {
        var sql = """
                SELECT decision, decided_by AS reviewer, decision_comment AS comment, decided_at
                FROM runs
                WHERE id = :runId
                    AND decision IS NOT NULL
                """;

        return client.sql(sql)
                .param("runId", runId)
                .query(RunDecision.class)
                .optional();
    }

    // The sweep's own SELECT ... FOR UPDATE SKIP LOCKED means two control planes never grab the
    // same lapsed run; attempt < maxAttempts decides requeue vs. fail per row in one statement,
    // and the CTE's INSERT writes each run's "lease_expired" event alongside the UPDATE. `lapsed`
    // keeps the holder's worker_id and attempt, which the requeue branch clears, for the
    // lease_expired event.
    public List<LeaseSweepResult> sweepExpiredLeases(final int maxAttempts) {
        var sql = """
                WITH lapsed AS (
                    SELECT id, worker_id, attempt
                    FROM runs
                    WHERE status = 'RUNNING'
                        AND lease_expires_at < now()
                    FOR UPDATE SKIP LOCKED
                ),
                expired AS (
                    UPDATE runs
                    SET status = CASE WHEN runs.attempt < :maxAttempts
                            THEN 'QUEUED'::run_status ELSE 'FAILED'::run_status END,
                        worker_id = CASE WHEN runs.attempt < :maxAttempts
                            THEN NULL ELSE runs.worker_id END,
                        claimed_at = CASE WHEN runs.attempt < :maxAttempts THEN NULL ELSE claimed_at END,
                        lease_expires_at = CASE WHEN runs.attempt < :maxAttempts
                            THEN NULL ELSE lease_expires_at END,
                        stage = CASE WHEN runs.attempt < :maxAttempts THEN NULL ELSE stage END,
                        finished_at = CASE WHEN runs.attempt < :maxAttempts
                            THEN finished_at ELSE now() END,
                        updated_at = now()
                    FROM lapsed
                    WHERE runs.id = lapsed.id
                    RETURNING runs.id, runs.status, lapsed.worker_id AS lapsed_worker_id,
                        lapsed.attempt AS lapsed_attempt
                ),
                logged AS (
                    INSERT INTO run_events (run_id, kind, stage, message, attempt, worker_id)
                    SELECT id, 'LEASE_EXPIRED', NULL, NULL, lapsed_attempt, lapsed_worker_id
                    FROM expired
                    RETURNING run_id
                )
                SELECT id, status FROM expired
                """;

        return client.sql(sql)
                .param("maxAttempts", maxAttempts)
                .query(LeaseSweepResult.class)
                .list();
    }

    // Never bind the List itself: JdbcClient expands an Iterable into "?, ?", which breaks CAST.
    private static String[] tagsArray(final List<String> tags) {
        return tags.toArray(String[]::new);
    }

    // The backslash is escaped first, so the escapes added for % and _ are not escaped again.
    // Postgres's default LIKE escape is already the backslash, so the predicate needs no ESCAPE.
    static String likeSubstring(final String search) {
        var escaped = search.replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");

        return "%" + escaped + "%";
    }

    private record EvaluationRow(boolean evaluationPassed, BigDecimal evaluationScore,
            String evaluationReasons) {
    }

    // Flat shape to map one row of RUN_COLUMNS plus request_hash; Run has no field for the hash.
    private record ExistingRunRow(UUID id, String task, RunStatus status, RunStage stage,
            int attempt, String workerId, Instant claimedAt, Instant leaseExpiresAt,
            Instant finishedAt, Instant createdAt, Instant updatedAt, RunPriority priority,
            List<String> tags, UUID retryOf, String requestHash) {

        ExistingRun toExistingRun() {
            return new ExistingRun(
                    new Run(id, task, status, stage, attempt, workerId, claimedAt,
                            leaseExpiresAt, finishedAt, createdAt, updatedAt, priority, tags,
                            retryOf),
                    requestHash);
        }
    }
}
