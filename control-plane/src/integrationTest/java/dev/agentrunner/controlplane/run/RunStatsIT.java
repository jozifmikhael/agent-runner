package dev.agentrunner.controlplane.run;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.stream.StreamSupport;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.transaction.support.TransactionTemplate;

import dev.agentrunner.controlplane.run.entity.StatsBucket;
import dev.agentrunner.controlplane.run.repository.RunStatsRepository;
import dev.agentrunner.controlplane.support.PostgresContainerConfig;
import dev.agentrunner.controlplane.support.TestApiKeys;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@Import(PostgresContainerConfig.class)
class RunStatsIT {

    private static final int DEFAULT_HOURS = 24;
    private static final int FIRST_ATTEMPT = 1;
    private static final int SECOND_ATTEMPT = 2;
    private static final List<String> COUNTS = List.of("submitted", "succeeded", "failed",
            "cancelled", "held");

    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    // Rows are placed relative to this hour and buckets are looked up by their start, so a test
    // that runs across the turn of an hour still finds them.
    private Instant hour;

    @Autowired
    private RestTestClient restTestClient;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private RunStatsRepository runStatsRepository;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @BeforeEach
    void truncateTables() {
        jdbcClient.sql("TRUNCATE TABLE run_events, runs").update();
        hour = Instant.now().truncatedTo(ChronoUnit.HOURS);
    }

    @Test
    void bucketsCountSubmittedAndFinishedByHour() {
        insertFinishedRun("SUCCEEDED", at(-3, 10), at(-2, 0));
        insertFinishedRun("SUCCEEDED", at(-3, 59), at(-2, 59));
        insertFinishedRun("FAILED", at(-2, 5), at(-1, 5));
        insertFinishedRun("SUCCEEDED", at(-DEFAULT_HOURS - 2, 0), at(-DEFAULT_HOURS - 1, 0));

        var stats = stats(DEFAULT_HOURS);

        assertThat(counts(bucket(stats, -3))).containsExactly(2L, 0L, 0L, 0L, 0L);
        assertThat(counts(bucket(stats, -2))).containsExactly(1L, 2L, 0L, 0L, 0L);
        assertThat(counts(bucket(stats, -1))).containsExactly(0L, 0L, 1L, 0L, 0L);
        assertThat(counts(stats.get("totals"))).containsExactly(3L, 2L, 1L, 0L, 0L);
    }

    // A half-hour zone, because whole-hour ones cannot tell a UTC hour from a local one.
    @Test
    void bucketsAreUtcHoursInAHalfHourSessionTimeZone() {
        insertFinishedRun("SUCCEEDED", at(-3, 10), at(-2, 10));

        var buckets = transactionTemplate.execute((status) -> {
            jdbcClient.sql("SET LOCAL TIME ZONE 'Asia/Kolkata'").update();

            return runStatsRepository.findBuckets(DEFAULT_HOURS);
        });

        assertThat(buckets).hasSize(DEFAULT_HOURS)
                .allSatisfy((bucket) -> assertThat(bucket.hourStart())
                        .isEqualTo(bucket.hourStart().truncatedTo(ChronoUnit.HOURS)));
        assertThat(buckets).filteredOn((bucket) -> bucket.submitted() == 1)
                .extracting(StatsBucket::hourStart)
                .containsExactly(at(-3, 0));
        assertThat(buckets).filteredOn((bucket) -> bucket.succeeded() == 1)
                .extracting(StatsBucket::hourStart)
                .containsExactly(at(-2, 0));
    }

    @Test
    void heldCountsGateHeldEvents() {
        var runId = insertFinishedRun("SUCCEEDED", at(-2, 0), at(-1, 30));
        insertEvent(runId, "GATE_HELD", "VERIFY", FIRST_ATTEMPT, at(-2, 40));
        insertEvent(runId, "APPROVED", "VERIFY", FIRST_ATTEMPT, at(-1, 30));

        var stats = stats(DEFAULT_HOURS);

        assertThat(bucket(stats, -2).get("held").asLong()).isEqualTo(1);
        assertThat(stats.get("totals").get("held").asLong()).isEqualTo(1);
    }

    @Test
    void cancelledCountsSeparately() {
        insertFinishedRun("CANCELLED", at(-1, 0), at(-1, 10));
        insertFinishedRun("FAILED", at(-1, 0), at(-1, 20));

        assertThat(counts(bucket(stats(DEFAULT_HOURS), -1))).containsExactly(2L, 0L, 1L, 1L, 0L);
    }

    @Test
    void queueCountsCurrentStatuses() {
        insertQueuedRun();
        insertQueuedRun();
        insertQueuedRun();
        insertRunningRun();
        insertRunningRun();
        insertHeldRun();
        insertFinishedRun("SUCCEEDED", at(-1, 0), at(-1, 10));

        var queue = stats(DEFAULT_HOURS).get("queue");

        assertThat(queue.get("queued").asLong()).isEqualTo(3);
        assertThat(queue.get("running").asLong()).isEqualTo(2);
        assertThat(queue.get("awaitingApproval").asLong()).isEqualTo(1);
    }

    @Test
    void tokensSumStageCompletedUsage() {
        var first = insertFinishedRun("SUCCEEDED", at(-2, 0), at(-1, 0));
        var second = insertFinishedRun("SUCCEEDED", at(-2, 0), at(-1, 0));
        insertUsage(first, "PLAN", at(-2, 1), 100, 10);
        insertUsage(first, "IMPLEMENT", at(-2, 2), 200, 20);
        insertUsage(second, "PLAN", at(-2, 3), 300, 30);
        insertUsage(second, "VERIFY", at(-DEFAULT_HOURS - 1, 0), 9000, 900);
        var withoutUsage = insertFinishedRun("SUCCEEDED", at(-2, 0), at(-1, 0));
        insertEvent(withoutUsage, "STAGE_COMPLETED", "PLAN", FIRST_ATTEMPT, at(-2, 4));

        var tokens = stats(DEFAULT_HOURS).get("tokens");

        assertThat(tokens.get("inputTokens").asLong()).isEqualTo(600);
        assertThat(tokens.get("outputTokens").asLong()).isEqualTo(60);
        assertThat(tokens.get("cacheReadInputTokens").asLong()).isEqualTo(6);
        assertThat(tokens.get("cacheCreationInputTokens").asLong()).isEqualTo(9);
        assertThat(tokens.get("runsWithUsage").asLong()).isEqualTo(2);
        assertThat(tokens.get("avgTokensPerRun").asLong()).isEqualTo(330);
    }

    @Test
    void stageTimesReportAverageAndP95InStageOrder() {
        var runId = insertFinishedRun("SUCCEEDED", at(-2, 0), at(-1, 0));
        insertStage(runId, "IMPLEMENT", FIRST_ATTEMPT, at(-2, 30), 5);
        insertStage(runId, "PLAN", FIRST_ATTEMPT, at(-DEFAULT_HOURS - 1, 0), 1000);
        for (var seconds = 1; seconds <= 21; seconds++) {
            insertStage(insertFinishedRun("SUCCEEDED", at(-2, 0), at(-1, 0)), "PLAN",
                    FIRST_ATTEMPT, at(-2, 10), seconds);
        }

        var stages = stats(DEFAULT_HOURS).get("stages");

        assertThat(stages.size()).isEqualTo(2);
        assertThat(stages.get(0).get("stage").asString()).isEqualTo("plan");
        assertThat(stages.get(0).get("count").asLong()).isEqualTo(21);
        assertThat(stages.get(0).get("avgMillis").asLong()).isEqualTo(11_000);
        assertThat(stages.get(0).get("p95Millis").asLong()).isEqualTo(20_000);
        assertThat(stages.get(1).get("stage").asString()).isEqualTo("implement");
        assertThat(stages.get(1).get("avgMillis").asLong()).isEqualTo(5_000);
    }

    @Test
    void stageTimesPairWithinAttempt() {
        var runId = insertFinishedRun("SUCCEEDED", at(-2, 0), at(-1, 0));
        insertEvent(runId, "STAGE_STARTED", "PLAN", SECOND_ATTEMPT, at(-2, 10));
        // The first worker lost its lease but was still reporting: its start is the newer one.
        insertEvent(runId, "STAGE_STARTED", "PLAN", FIRST_ATTEMPT, at(-2, 11));
        insertEvent(runId, "STAGE_COMPLETED", "PLAN", SECOND_ATTEMPT, at(-2, 12));

        var stages = stats(DEFAULT_HOURS).get("stages");

        assertThat(stages.size()).isEqualTo(1);
        assertThat(stages.get(0).get("count").asLong()).isEqualTo(1);
        assertThat(stages.get(0).get("avgMillis").asLong()).isEqualTo(120_000);
    }

    @Test
    void unfinishedStageIsNotTimed() {
        var runId = insertFinishedRun("SUCCEEDED", at(-2, 0), at(-1, 0));
        insertStage(runId, "PLAN", FIRST_ATTEMPT, at(-2, 10), 30);
        insertEvent(runId, "STAGE_STARTED", "IMPLEMENT", FIRST_ATTEMPT, at(-2, 20));

        var stages = stats(DEFAULT_HOURS).get("stages");

        assertThat(stages.size()).isEqualTo(1);
        assertThat(stages.get(0).get("stage").asString()).isEqualTo("plan");
        assertThat(stages.get(0).get("count").asLong()).isEqualTo(1);
    }

    @Test
    void completionWithoutARecordedStartIsNotTimed() {
        var runId = insertFinishedRun("SUCCEEDED", at(-2, 0), at(-1, 0));
        insertEvent(runId, "STAGE_COMPLETED", "PLAN", FIRST_ATTEMPT, at(-2, 10));

        assertThat(stats(DEFAULT_HOURS).get("stages").size()).isZero();
    }

    @Test
    void totalsEqualSumOfBuckets() {
        insertFinishedRun("SUCCEEDED", at(-5, 0), at(-4, 0));
        insertFinishedRun("FAILED", at(-3, 0), at(-2, 0));
        insertFinishedRun("CANCELLED", at(-3, 0), at(-1, 0));
        insertEvent(insertHeldRun(), "GATE_HELD", "VERIFY", FIRST_ATTEMPT, at(-1, 0));

        var stats = stats(DEFAULT_HOURS);

        for (var count : COUNTS) {
            var sum = StreamSupport.stream(stats.get("buckets").spliterator(), false)
                    .mapToLong((bucket) -> bucket.get(count).asLong())
                    .sum();
            assertThat(stats.get("totals").get(count).asLong()).as(count).isPositive()
                    .isEqualTo(sum);
        }
    }

    @Test
    void emptyWindowReturnsZeroFilledBuckets() {
        var stats = stats(168);

        assertThat(stats.get("hours").asInt()).isEqualTo(168);
        assertThat(stats.get("buckets").size()).isEqualTo(168);
        var first = Instant.parse(stats.get("buckets").get(0).get("hourStart").asString());
        for (var index = 0; index < 168; index++) {
            var bucket = stats.get("buckets").get(index);
            assertThat(Instant.parse(bucket.get("hourStart").asString()))
                    .isEqualTo(first.plus(index, ChronoUnit.HOURS));
            assertThat(counts(bucket)).containsExactly(0L, 0L, 0L, 0L, 0L);
        }
        var generatedAt = Instant.parse(stats.get("generatedAt").asString());
        assertThat(first.plus(167, ChronoUnit.HOURS))
                .isEqualTo(generatedAt.truncatedTo(ChronoUnit.HOURS));
        assertThat(stats.get("stages").size()).isZero();
        assertThat(stats.get("tokens").get("avgTokensPerRun").asLong()).isZero();
    }

    private JsonNode stats(final int hours) {
        var body = restTestClient.get()
                .uri("/api/v1/runs/stats?hours={hours}", hours)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();

        return jsonMapper.readTree(body);
    }

    private Instant at(final int hourOffset, final int minute) {
        return hour.plus(hourOffset, ChronoUnit.HOURS).plus(minute, ChronoUnit.MINUTES);
    }

    private JsonNode bucket(final JsonNode stats, final int hourOffset) {
        return StreamSupport.stream(stats.get("buckets").spliterator(), false)
                .filter((bucket) -> Instant.parse(bucket.get("hourStart").asString())
                        .equals(at(hourOffset, 0)))
                .findFirst()
                .orElseThrow();
    }

    private static List<Long> counts(final JsonNode node) {
        return COUNTS.stream()
                .map((count) -> node.get(count).asLong())
                .toList();
    }

    private UUID insertFinishedRun(final String status, final Instant createdAt,
            final Instant finishedAt) {
        return jdbcClient.sql("""
                INSERT INTO runs (task, status, attempt, created_at, finished_at)
                VALUES ('x', :status::run_status, 1, :createdAt::timestamptz,
                    :finishedAt::timestamptz)
                RETURNING id
                """)
                .param("status", status)
                .param("createdAt", createdAt.toString())
                .param("finishedAt", finishedAt.toString())
                .query(UUID.class)
                .single();
    }

    private void insertQueuedRun() {
        jdbcClient.sql("INSERT INTO runs (task) VALUES ('x')").update();
    }

    private void insertRunningRun() {
        jdbcClient.sql("""
                INSERT INTO runs (task, status, attempt, worker_id, claimed_at, lease_expires_at)
                VALUES ('x', 'RUNNING', 1, 'worker-1', now(), now() + interval '1 hour')
                """)
                .update();
    }

    private UUID insertHeldRun() {
        return jdbcClient.sql("""
                INSERT INTO runs (task, status, attempt, evaluation_passed, evaluation_score,
                    evaluation_reasons)
                VALUES ('x', 'AWAITING_APPROVAL', 1, false, 0.1, '[]')
                RETURNING id
                """)
                .query(UUID.class)
                .single();
    }

    private void insertStage(final UUID runId, final String stage, final int attempt,
            final Instant startedAt, final int seconds) {
        insertEvent(runId, "STAGE_STARTED", stage, attempt, startedAt);
        insertEvent(runId, "STAGE_COMPLETED", stage, attempt, startedAt.plusSeconds(seconds));
    }

    private void insertEvent(final UUID runId, final String kind, final String stage,
            final int attempt, final Instant createdAt) {
        jdbcClient.sql("""
                INSERT INTO run_events (run_id, kind, stage, attempt, worker_id, created_at)
                VALUES (:runId, :kind::run_event_kind, :stage, :attempt, 'worker-1',
                    :createdAt::timestamptz)
                """)
                .param("runId", runId)
                .param("kind", kind)
                .param("stage", stage)
                .param("attempt", attempt)
                .param("createdAt", createdAt.toString())
                .update();
    }

    private void insertUsage(final UUID runId, final String stage, final Instant createdAt,
            final int inputTokens, final int outputTokens) {
        jdbcClient.sql("""
                INSERT INTO run_events (run_id, kind, stage, attempt, worker_id, created_at, model,
                    input_tokens, output_tokens, cache_read_input_tokens,
                    cache_creation_input_tokens)
                VALUES (:runId, 'STAGE_COMPLETED', :stage, 1, 'worker-1', :createdAt::timestamptz,
                    'fake', :inputTokens, :outputTokens, 2, 3)
                """)
                .param("runId", runId)
                .param("stage", stage)
                .param("createdAt", createdAt.toString())
                .param("inputTokens", inputTokens)
                .param("outputTokens", outputTokens)
                .update();
    }
}
