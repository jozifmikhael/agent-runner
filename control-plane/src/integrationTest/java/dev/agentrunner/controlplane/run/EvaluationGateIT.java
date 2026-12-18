package dev.agentrunner.controlplane.run;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient;

import dev.agentrunner.controlplane.run.dto.EvaluationRequest;
import dev.agentrunner.controlplane.run.dto.HeartbeatRequest;
import dev.agentrunner.controlplane.run.dto.RunCompletionRequest;
import dev.agentrunner.controlplane.run.dto.RunEventRequest;
import dev.agentrunner.controlplane.run.dto.RunRequest;
import dev.agentrunner.controlplane.run.dto.RunResponse;
import dev.agentrunner.controlplane.run.entity.CompletionStatus;
import dev.agentrunner.controlplane.run.entity.Evaluation;
import dev.agentrunner.controlplane.run.entity.RunStage;
import dev.agentrunner.controlplane.run.exception.RunNotHeldException;
import dev.agentrunner.controlplane.run.service.LeaseSweepService;
import dev.agentrunner.controlplane.run.service.RunService;
import dev.agentrunner.controlplane.support.PostgresContainerConfig;
import dev.agentrunner.controlplane.support.TestApiKeys;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@Import(PostgresContainerConfig.class)
class EvaluationGateIT {

    private static final String WORKER_ID = "worker-1";
    private static final int FIRST_ATTEMPT = 1;
    private static final String COMPLETION_URI =
            "/api/v1/workers/{workerId}/runs/{runId}/completion";
    private static final int CONCURRENT_COMPLETIONS = 8;
    private static final Duration TASK_TIMEOUT = Duration.ofSeconds(10);
    private static final String HELD_MESSAGE = "passed=false score=0.200 min-score=0.800";

    @Autowired
    private RestTestClient restTestClient;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private RunService runService;

    @Autowired
    private LeaseSweepService leaseSweepService;

    @BeforeEach
    void truncateRuns() {
        jdbcClient.sql("TRUNCATE TABLE run_events, runs").update();
    }

    @Test
    void lowScoreHoldsTheRunWithoutALeaseAndLogsCompletedThenGateHeld() {
        var runId = submitAndClaim();

        complete(runId, evaluation(false, 0.2, "weak"));

        var row = jdbcClient.sql("SELECT status::text, worker_id, lease_expires_at, finished_at, "
                + "claimed_at, attempt FROM runs WHERE id = :id")
                .param("id", runId)
                .query()
                .singleRow();
        assertThat(row.get("status")).isEqualTo("AWAITING_APPROVAL");
        assertThat(row.get("lease_expires_at")).isNull();
        assertThat(row.get("finished_at")).isNull();
        assertThat(row.get("worker_id")).isEqualTo(WORKER_ID);
        assertThat(row.get("claimed_at")).isNotNull();
        assertThat(row.get("attempt")).isEqualTo(FIRST_ATTEMPT);
        var events = jdbcClient.sql("SELECT kind::text, message FROM run_events "
                + "WHERE run_id = :id ORDER BY id")
                .param("id", runId)
                .query()
                .listOfRows();
        assertThat(events).extracting((event) -> event.get("kind"))
                .containsExactly("COMPLETED", "GATE_HELD");
        assertThat(events.get(1).get("message")).isEqualTo(HELD_MESSAGE);
    }

    @Test
    void passingScoreSucceedsAndTheDetailShowsTheEvaluation() {
        var runId = submitAndClaim();

        complete(runId, evaluation(true, 0.9, "good"));

        restTestClient.get()
                .uri("/api/v1/runs/{runId}", runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("succeeded")
                .jsonPath("$.finishedAt").exists()
                .jsonPath("$.evaluation.passed").isEqualTo(true)
                .jsonPath("$.evaluation.score").isEqualTo(0.9)
                .jsonPath("$.evaluation.reasons[0]").isEqualTo("good")
                .jsonPath("$.events.length()").isEqualTo(1);
    }

    @Test
    void scoreRoundsBeforeTheGate() {
        var rounded = submitAndClaim();
        complete(rounded, evaluation(true, 0.7995));
        var held = submitAndClaim();
        complete(held, evaluation(true, 0.7994));

        assertThat(statusOf(rounded)).isEqualTo("SUCCEEDED");
        assertThat(storedScore(rounded)).isEqualByComparingTo("0.800");
        restTestClient.get()
                .uri("/api/v1/runs/{runId}", rounded)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.evaluation.score").isEqualTo(0.8);
        assertThat(statusOf(held)).isEqualTo("AWAITING_APPROVAL");
    }

    @Test
    void failedCompletionHasNoEvaluationOnTheDetail() {
        var runId = submitAndClaim();

        restTestClient.post()
                .uri(COMPLETION_URI, WORKER_ID, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new RunCompletionRequest(FIRST_ATTEMPT, CompletionStatus.FAILED))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("failed");

        restTestClient.get()
                .uri("/api/v1/runs/{runId}", runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.evaluation").isEmpty();
    }

    @Test
    void workerWritesToAHeldRunReturnConflict() {
        var runId = submitAndClaim();
        complete(runId, evaluation(false, 0.2));

        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/events", WORKER_ID, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new RunEventRequest(FIRST_ATTEMPT, RunStage.PLAN, "late"))
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.CONFLICT)
                .expectBody()
                .jsonPath("$.type").isEqualTo("urn:agent-runner:problem:run-not-held");
        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/heartbeat", WORKER_ID, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new HeartbeatRequest(FIRST_ATTEMPT))
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.CONFLICT)
                .expectBody()
                .jsonPath("$.type").isEqualTo("urn:agent-runner:problem:run-not-held");
        restTestClient.post()
                .uri(COMPLETION_URI, WORKER_ID, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new RunCompletionRequest(FIRST_ATTEMPT, CompletionStatus.SUCCEEDED,
                        evaluation(true, 1.0)))
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.CONFLICT)
                .expectBody()
                .jsonPath("$.type").isEqualTo("urn:agent-runner:problem:run-not-held");
    }

    @Test
    void aHeldRunIsNeverClaimed() {
        var runId = submitAndClaim();
        complete(runId, evaluation(false, 0.2));

        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/claims?waitSeconds=0", "worker-2")
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization("worker-2"))
                .exchange()
                .expectStatus().isNoContent();
    }

    @Test
    void theSweepNeverTouchesAHeldRun() {
        var held = submitAndClaim();
        complete(held, evaluation(false, 0.2));
        var lapsed = submitAndClaim();
        jdbcClient.sql("UPDATE runs SET lease_expires_at = now() - interval '1 second' "
                + "WHERE id = :id")
                .param("id", lapsed)
                .update();

        leaseSweepService.sweepExpiredLeases();

        assertThat(statusOf(lapsed)).as("the sweep ran").isEqualTo("QUEUED");
        assertThat(statusOf(held)).isEqualTo("AWAITING_APPROVAL");
        assertThat(eventKinds(held)).containsExactly("COMPLETED", "GATE_HELD");
    }

    @Test
    void concurrentCompletionsOfOneAttemptHoldExactlyOnce() throws Exception {
        var runId = submitAndClaim();
        var evaluation = new Evaluation(false, new BigDecimal("0.200"), List.of());
        var startingGun = new CountDownLatch(1);

        try (var executor = Executors.newFixedThreadPool(CONCURRENT_COMPLETIONS)) {
            var futures = IntStream.range(0, CONCURRENT_COMPLETIONS)
                    .<Callable<Boolean>>mapToObj((i) -> () -> {
                        startingGun.await();
                        try {
                            runService.complete(runId, WORKER_ID, FIRST_ATTEMPT,
                                    CompletionStatus.SUCCEEDED, "done", null, evaluation);
                            return true;
                        } catch (RunNotHeldException e) {
                            return false;
                        }
                    })
                    .map(executor::submit)
                    .toList();
            startingGun.countDown();

            var winners = 0;
            for (var future : futures) {
                if (await(future)) {
                    winners++;
                }
            }

            assertThat(winners).isEqualTo(1);
        }
        assertThat(eventKinds(runId)).containsExactly("COMPLETED", "GATE_HELD");
    }

    @Test
    void listFilterReturnsOnlyHeldRuns() {
        var held = submitAndClaim();
        complete(held, evaluation(false, 0.2));
        var passed = submitAndClaim();
        complete(passed, evaluation(true, 1.0));

        restTestClient.get()
                .uri("/api/v1/runs?status=awaiting_approval")
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.items.length()").isEqualTo(1)
                .jsonPath("$.items[0].id").isEqualTo(held.toString());
    }

    @Test
    void theDatabaseRefusesAHeldRunWithALease() {
        var runId = submitAndClaim();
        complete(runId, evaluation(false, 0.2));

        assertThatThrownBy(() -> jdbcClient
                .sql("UPDATE runs SET lease_expires_at = now() WHERE id = :id")
                .param("id", runId)
                .update()).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbcClient
                .sql("INSERT INTO runs (task, status) VALUES ('t', 'AWAITING_APPROVAL')")
                .update()).isInstanceOf(DataIntegrityViolationException.class);
    }

    private UUID submitAndClaim() {
        var created = restTestClient.post()
                .uri("/api/v1/runs")
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .body(new RunRequest("do the thing", null, null))
                .exchange()
                .expectStatus().isCreated()
                .expectBody(RunResponse.class)
                .returnResult()
                .getResponseBody();
        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/claims", WORKER_ID)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.id").isEqualTo(created.id().toString());

        return created.id();
    }

    private void complete(final UUID runId, final EvaluationRequest evaluation) {
        restTestClient.post()
                .uri(COMPLETION_URI, WORKER_ID, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new RunCompletionRequest(FIRST_ATTEMPT, CompletionStatus.SUCCEEDED,
                        evaluation))
                .exchange()
                .expectStatus().isOk();
    }

    private static EvaluationRequest evaluation(final boolean passed, final double score,
            final String... reasons) {
        return new EvaluationRequest(passed, score, List.of(reasons));
    }

    private String statusOf(final UUID runId) {
        return jdbcClient.sql("SELECT status::text FROM runs WHERE id = :id")
                .param("id", runId)
                .query(String.class)
                .single();
    }

    private BigDecimal storedScore(final UUID runId) {
        return jdbcClient.sql("SELECT evaluation_score FROM runs WHERE id = :id")
                .param("id", runId)
                .query(BigDecimal.class)
                .single();
    }

    private List<String> eventKinds(final UUID runId) {
        return jdbcClient.sql("SELECT kind::text FROM run_events WHERE run_id = :id ORDER BY id")
                .param("id", runId)
                .query(String.class)
                .list();
    }

    private boolean await(final Future<Boolean> future) {
        try {
            return future.get(TASK_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException | ExecutionException | TimeoutException e) {
            throw new IllegalStateException("Completion task failed", e);
        }
    }
}
