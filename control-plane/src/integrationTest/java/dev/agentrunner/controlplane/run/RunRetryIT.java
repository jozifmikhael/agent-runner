package dev.agentrunner.controlplane.run;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient;

import dev.agentrunner.controlplane.run.entity.RunPriority;
import dev.agentrunner.controlplane.run.entity.RunStatus;
import dev.agentrunner.controlplane.run.repository.RunRepository;
import dev.agentrunner.controlplane.run.service.RunService;
import dev.agentrunner.controlplane.run.service.RunSubmission;
import dev.agentrunner.controlplane.support.PostgresContainerConfig;
import dev.agentrunner.controlplane.support.TestApiKeys;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@Import(PostgresContainerConfig.class)
class RunRetryIT {

    private static final String RETRY_URI = "/api/v1/runs/{runId}/retry";
    private static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    private static final String KEY = "retry-key-1";
    private static final String NOT_FINISHED_TYPE = "urn:agent-runner:problem:run-not-finished";
    private static final int MAX_QUEUE_DEPTH = 10; // application.yaml in integrationTest
    private static final int RACE_ROUNDS = 100;
    private static final int CONCURRENT_RETRIES = 8;
    private static final Duration TASK_TIMEOUT = Duration.ofSeconds(10);

    @Autowired
    private RestTestClient restTestClient;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private RunRepository runRepository;

    @Autowired
    private RunService runService;

    @BeforeEach
    void truncateRuns() {
        jdbcClient.sql("TRUNCATE TABLE run_events, runs").update();
    }

    @ParameterizedTest
    @EnumSource(value = RunStatus.class, names = { "SUCCEEDED", "FAILED", "CANCELLED" })
    void retryOfAFinishedRunCreatesALinkedQueuedRun(final RunStatus finished) {
        var sourceId = seed(finished, "t", RunPriority.NORMAL, List.of());

        retry(sourceId, null)
                .expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.status").isEqualTo("queued")
                .jsonPath("$.retryOf").isEqualTo(sourceId.toString());
    }

    @Test
    void retryOfCancelledRunCopiesTaskPriorityAndTags() {
        var sourceId = seed(RunStatus.CANCELLED, "t", RunPriority.HIGH, List.of("b", "a"));
        var updatedAtBefore = updatedAt(sourceId);

        retry(sourceId, null)
                .expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.task").isEqualTo("t")
                .jsonPath("$.priority").isEqualTo("high")
                .jsonPath("$.tags[0]").isEqualTo("b")
                .jsonPath("$.tags[1]").isEqualTo("a")
                .jsonPath("$.tags.length()").isEqualTo(2)
                .jsonPath("$.attempt").isEqualTo(0)
                .jsonPath("$.workerId").isEmpty()
                .jsonPath("$.stage").isEmpty()
                .jsonPath("$.finishedAt").isEmpty();

        assertThat(statusOf(sourceId)).isEqualTo("CANCELLED");
        assertThat(updatedAt(sourceId)).isEqualTo(updatedAtBefore);
    }

    @Test
    void retryWithoutKeyCreatesLinkedRun() {
        var sourceId = seed(RunStatus.FAILED, "t", RunPriority.NORMAL, List.of());

        retry(sourceId, null).expectStatus().isCreated();

        var row = jdbcClient.sql("SELECT count(*) FROM runs WHERE retry_of = :id "
                + "AND idempotency_key IS NULL")
                .param("id", sourceId)
                .query(Long.class)
                .single();
        assertThat(row).isEqualTo(1);
    }

    @ParameterizedTest
    @EnumSource(value = RunStatus.class,
            names = { "QUEUED", "RUNNING", "AWAITING_APPROVAL" })
    void retryingAnUnfinishedRunReturnsConflict(final RunStatus unfinished) {
        var sourceId = seed(unfinished, "t", RunPriority.NORMAL, List.of());

        retry(sourceId, null)
                .expectStatus().isEqualTo(HttpStatus.CONFLICT)
                .expectBody()
                .jsonPath("$.type").isEqualTo(NOT_FINISHED_TYPE);

        assertThat(runCount()).isEqualTo(1);
    }

    @Test
    void retryUnknownRunReturnsNotFound() {
        retry(UUID.randomUUID(), null)
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.type").isEqualTo("urn:agent-runner:problem:run-not-found");
    }

    @Test
    void retryReplayReturnsTheExistingRun() {
        var sourceId = seed(RunStatus.FAILED, "t", RunPriority.NORMAL, List.of());
        var created = retry(sourceId, KEY).expectStatus().isCreated().returnResult(String.class);

        var replayed = retry(sourceId, KEY).expectStatus().isOk().returnResult(String.class);

        assertThat(replayed.getResponseHeaders().getLocation())
                .isEqualTo(created.getResponseHeaders().getLocation());
        assertThat(runCount()).isEqualTo(2);
    }

    @Test
    void retryKeyReusedForAnotherSourceIsRejected() {
        var first = seed(RunStatus.FAILED, "a", RunPriority.NORMAL, List.of());
        var second = seed(RunStatus.FAILED, "b", RunPriority.NORMAL, List.of());
        retry(first, KEY).expectStatus().isCreated();

        retry(second, KEY)
                .expectStatus().isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT)
                .expectBody()
                .jsonPath("$.type").isEqualTo("urn:agent-runner:problem:idempotency-key-reused");
    }

    @Test
    void submitKeyReusedForRetryIsRejected() {
        var sourceId = seed(RunStatus.FAILED, "t", RunPriority.NORMAL, List.of());
        restTestClient.post()
                .uri("/api/v1/runs")
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .header(IDEMPOTENCY_KEY, KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"task\":\"x\"}")
                .exchange()
                .expectStatus().isCreated();

        retry(sourceId, KEY)
                .expectStatus().isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT)
                .expectBody()
                .jsonPath("$.type").isEqualTo("urn:agent-runner:problem:idempotency-key-reused");
    }

    @Test
    void retryWhenQueueFullReturnsServiceUnavailable() {
        var sourceId = seed(RunStatus.FAILED, "t", RunPriority.NORMAL, List.of());
        fillQueue();

        retry(sourceId, null)
                .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
                .expectHeader().valueEquals("Retry-After", "5");

        assertThat(retriesOf(sourceId)).isZero();
    }

    @Test
    void retryReplayIgnoresQueueFull() {
        var sourceId = seed(RunStatus.FAILED, "t", RunPriority.NORMAL, List.of());
        var created = retry(sourceId, KEY).expectStatus().isCreated().returnResult(String.class);
        fillQueue();

        var replayed = retry(sourceId, KEY).expectStatus().isOk().returnResult(String.class);

        assertThat(replayed.getResponseHeaders().getLocation())
                .isEqualTo(created.getResponseHeaders().getLocation());
    }

    @Test
    void workerKeyCannotRetry() {
        var sourceId = seed(RunStatus.FAILED, "t", RunPriority.NORMAL, List.of());

        restTestClient.post()
                .uri(RETRY_URI, sourceId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization("worker-1"))
                .exchange()
                .expectStatus().isForbidden()
                .expectBody()
                .jsonPath("$.type").isEqualTo("urn:agent-runner:problem:forbidden");
        assertThat(runCount()).isEqualTo(1);
    }

    @Test
    void theDatabaseRefusesARetryOfAnUnknownRun() {
        var runId = seed(RunStatus.SUCCEEDED, "t", RunPriority.NORMAL, List.of());

        assertThatThrownBy(() -> jdbcClient
                .sql("UPDATE runs SET retry_of = :unknown WHERE id = :id")
                .param("unknown", UUID.randomUUID())
                .param("id", runId)
                .update())
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("fk_runs_retry_of");
    }

    @Test
    void concurrentRetriesWithOneKeyCreateOneRun() throws Exception {
        for (var round = 0; round < RACE_ROUNDS; round++) {
            jdbcClient.sql("TRUNCATE TABLE run_events, runs").update();
            var sourceId = seed(RunStatus.SUCCEEDED, "t", RunPriority.NORMAL, List.of());
            var key = "race-" + round;
            var startingGun = new CountDownLatch(1);

            List<Object> outcomes;
            try (var executor = Executors.newFixedThreadPool(CONCURRENT_RETRIES)) {
                var futures = new ArrayList<Future<Object>>();
                IntStream.range(0, CONCURRENT_RETRIES).forEach((i) -> futures.add(
                        executor.submit(() -> {
                            startingGun.await();
                            try {
                                return (Object) runService.retry(sourceId, key);
                            } catch (Exception e) {
                                return e;
                            }
                        })));
                startingGun.countDown();
                outcomes = futures.stream().map(RunRetryIT::await).toList();
            }

            assertThat(outcomes).as("round %d", round)
                    .allSatisfy((outcome) -> assertThat(outcome).isInstanceOf(RunSubmission.class));
            var submissions = outcomes.stream().map((outcome) -> (RunSubmission) outcome).toList();
            assertThat(submissions.stream().filter(RunSubmission::created).count())
                    .as("round %d", round).isEqualTo(1);
            assertThat(submissions.stream().map((s) -> s.run().id()).distinct())
                    .as("round %d", round).hasSize(1);
            assertThat(retriesOf(sourceId)).as("round %d", round).isEqualTo(1);
        }
    }

    private RestTestClient.ResponseSpec retry(final UUID sourceId, final String key) {
        var request = restTestClient.post()
                .uri(RETRY_URI, sourceId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization());
        if (key != null) {
            request = request.header(IDEMPOTENCY_KEY, key);
        }

        return request.exchange();
    }

    // Satisfies every runs constraint for the status: a finish time for terminal ones (V17), a
    // worker, claim time and lease for RUNNING (V5), and an evaluation with no lease or finish
    // time for AWAITING_APPROVAL (V12).
    private UUID seed(final RunStatus status, final String task, final RunPriority priority,
            final List<String> tags) {
        var sql = switch (status) {
            case QUEUED -> "";
            case RUNNING -> ", worker_id = 'worker-1', claimed_at = now(), "
                    + "lease_expires_at = now() + interval '1 minute', attempt = 1";
            case AWAITING_APPROVAL -> ", evaluation_passed = false, evaluation_score = 0.2, "
                    + "evaluation_reasons = '[]'::jsonb, attempt = 1";
            default -> ", finished_at = now(), attempt = 1";
        };
        var id = runRepository.createRun(task, priority, tags).id();
        jdbcClient.sql("UPDATE runs SET status = CAST(:status AS run_status)" + sql
                + " WHERE id = :id")
                .param("status", status.name())
                .param("id", id)
                .update();

        return id;
    }

    private void fillQueue() {
        IntStream.range(0, MAX_QUEUE_DEPTH)
                .forEach((i) -> runRepository.createRun("fill", RunPriority.NORMAL, List.of()));
    }

    private String statusOf(final UUID runId) {
        return jdbcClient.sql("SELECT status::text FROM runs WHERE id = :id")
                .param("id", runId)
                .query(String.class)
                .single();
    }

    private Object updatedAt(final UUID runId) {
        return jdbcClient.sql("SELECT updated_at FROM runs WHERE id = :id")
                .param("id", runId)
                .query((rs, n) -> rs.getTimestamp(1))
                .single();
    }

    private long runCount() {
        return jdbcClient.sql("SELECT count(*) FROM runs").query(Long.class).single();
    }

    private long retriesOf(final UUID sourceId) {
        return jdbcClient.sql("SELECT count(*) FROM runs WHERE retry_of = :id")
                .param("id", sourceId)
                .query(Long.class)
                .single();
    }

    private static <T> T await(final Future<T> future) {
        try {
            return future.get(TASK_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException | ExecutionException | TimeoutException e) {
            throw new IllegalStateException("Race task failed", e);
        }
    }
}
