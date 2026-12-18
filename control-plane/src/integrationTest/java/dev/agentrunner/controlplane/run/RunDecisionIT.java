package dev.agentrunner.controlplane.run;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import dev.agentrunner.controlplane.run.dto.RunDecisionRequest;
import dev.agentrunner.controlplane.run.dto.RunRequest;
import dev.agentrunner.controlplane.run.dto.RunResponse;
import dev.agentrunner.controlplane.run.entity.CompletionStatus;
import dev.agentrunner.controlplane.run.entity.Decision;
import dev.agentrunner.controlplane.run.exception.RunNotAwaitingApprovalException;
import dev.agentrunner.controlplane.run.service.RunService;
import dev.agentrunner.controlplane.support.PostgresContainerConfig;
import dev.agentrunner.controlplane.support.TestApiKeys;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@Import(PostgresContainerConfig.class)
class RunDecisionIT {

    private static final String WORKER_ID = "worker-1";
    private static final int FIRST_ATTEMPT = 1;
    private static final String COMPLETION_URI =
            "/api/v1/workers/{workerId}/runs/{runId}/completion";
    private static final String DECISION_URI = "/api/v1/runs/{runId}/decision";
    private static final String REVIEWER = "alice";
    private static final String COMMENT = "<b>checked</b> by hand";
    private static final int CONCURRENT_DECISIONS = 8;
    private static final Duration TASK_TIMEOUT = Duration.ofSeconds(10);

    @Autowired
    private RestTestClient restTestClient;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private RunService runService;

    @BeforeEach
    void truncateRuns() {
        jdbcClient.sql("TRUNCATE TABLE run_events, runs").update();
    }

    @Test
    void approvingAHeldRunSucceedsItAndRecordsTheDecision() {
        var runId = submitClaimAndHold();

        restTestClient.post()
                .uri(DECISION_URI, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .body(new RunDecisionRequest(Decision.APPROVED, REVIEWER, COMMENT))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("succeeded")
                .jsonPath("$.finishedAt").exists();

        restTestClient.get()
                .uri("/api/v1/runs/{runId}", runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("succeeded")
                .jsonPath("$.decision.decision").isEqualTo("approved")
                .jsonPath("$.decision.reviewer").isEqualTo(REVIEWER)
                .jsonPath("$.decision.comment").isEqualTo(COMMENT)
                .jsonPath("$.decision.decidedAt").exists()
                .jsonPath("$.events[-1:].kind").isEqualTo("approved")
                .jsonPath("$.events[-1:].message").isEqualTo(REVIEWER);
    }

    @Test
    void rejectingAHeldRunFailsIt() {
        var runId = submitClaimAndHold();

        restTestClient.post()
                .uri(DECISION_URI, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .body(new RunDecisionRequest(Decision.REJECTED, REVIEWER, null))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("failed")
                .jsonPath("$.finishedAt").exists();

        restTestClient.get()
                .uri("/api/v1/runs/{runId}", runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.decision.decision").isEqualTo("rejected")
                .jsonPath("$.decision.comment").isEmpty()
                .jsonPath("$.events[-1:].kind").isEqualTo("rejected");
    }

    @Test
    void anUndecidedRunHasNoDecisionOnTheDetail() {
        var runId = submitClaimAndHold();

        restTestClient.get()
                .uri("/api/v1/runs/{runId}", runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.decision").isEmpty();
    }

    @Test
    void decidingTwiceReturnsConflict() {
        var runId = submitClaimAndHold();
        decide(runId, Decision.APPROVED);

        restTestClient.post()
                .uri(DECISION_URI, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .body(new RunDecisionRequest(Decision.REJECTED, "bob", null))
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.CONFLICT)
                .expectBody()
                .jsonPath("$.type")
                .isEqualTo("urn:agent-runner:problem:run-not-awaiting-approval");
        assertThat(statusOf(runId)).isEqualTo("SUCCEEDED");
        assertThat(eventKinds(runId)).containsExactly("COMPLETED", "GATE_HELD", "APPROVED");
    }

    @Test
    void decidingARunningRunReturnsConflictAndLeavesItsLease() {
        var runId = submitAndClaim();
        var leaseBefore = leaseOf(runId);

        restTestClient.post()
                .uri(DECISION_URI, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .body(new RunDecisionRequest(Decision.APPROVED, REVIEWER, null))
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.CONFLICT)
                .expectBody()
                .jsonPath("$.type")
                .isEqualTo("urn:agent-runner:problem:run-not-awaiting-approval");

        assertThat(statusOf(runId)).isEqualTo("RUNNING");
        assertThat(leaseOf(runId)).isEqualTo(leaseBefore);
        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/heartbeat", WORKER_ID, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new HeartbeatRequest(FIRST_ATTEMPT))
                .exchange()
                .expectStatus().isOk();
    }

    @Test
    void decidingAnUnknownRunReturnsNotFound() {
        restTestClient.post()
                .uri(DECISION_URI, UUID.randomUUID())
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .body(new RunDecisionRequest(Decision.APPROVED, REVIEWER, null))
                .exchange()
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.type").isEqualTo("urn:agent-runner:problem:run-not-found");
    }

    @Test
    void concurrentDecisionsLetExactlyOneWin() throws Exception {
        var runId = submitClaimAndHold();
        var startingGun = new CountDownLatch(1);

        try (var executor = Executors.newFixedThreadPool(CONCURRENT_DECISIONS)) {
            var futures = IntStream.range(0, CONCURRENT_DECISIONS)
                    .<Callable<Decision>>mapToObj((i) -> () -> {
                        var decision = i % 2 == 0 ? Decision.APPROVED : Decision.REJECTED;
                        startingGun.await();
                        try {
                            runService.decide(runId, decision, "reviewer-" + i, null);
                            return decision;
                        } catch (RunNotAwaitingApprovalException e) {
                            return null;
                        }
                    })
                    .map(executor::submit)
                    .toList();
            startingGun.countDown();

            var winners = futures.stream().map(RunDecisionIT::await).filter((d) -> d != null)
                    .toList();

            assertThat(winners).hasSize(1);
            var winner = winners.getFirst();
            assertThat(statusOf(runId)).isEqualTo(winner.resultingStatus().name());
            assertThat(eventKinds(runId)).containsExactly("COMPLETED", "GATE_HELD",
                    winner.name());
        }
    }

    @Test
    void theDatabaseRefusesADecisionOnARunThatSkippedTheGate() {
        var runId = submitAndClaim();
        restTestClient.post()
                .uri(COMPLETION_URI, WORKER_ID, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new RunCompletionRequest(FIRST_ATTEMPT, CompletionStatus.FAILED))
                .exchange()
                .expectStatus().isOk();

        assertThatThrownBy(() -> jdbcClient
                .sql("UPDATE runs SET decision = 'REJECTED', decided_by = 'x', "
                        + "decided_at = now() WHERE id = :id")
                .param("id", runId)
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

    private UUID submitClaimAndHold() {
        var runId = submitAndClaim();
        restTestClient.post()
                .uri(COMPLETION_URI, WORKER_ID, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new RunCompletionRequest(FIRST_ATTEMPT, CompletionStatus.SUCCEEDED,
                        new EvaluationRequest(false, 0.2, List.of())))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("awaiting_approval");

        return runId;
    }

    private void decide(final UUID runId, final Decision decision) {
        restTestClient.post()
                .uri(DECISION_URI, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .body(new RunDecisionRequest(decision, REVIEWER, null))
                .exchange()
                .expectStatus().isOk();
    }

    private String statusOf(final UUID runId) {
        return jdbcClient.sql("SELECT status::text FROM runs WHERE id = :id")
                .param("id", runId)
                .query(String.class)
                .single();
    }

    private Object leaseOf(final UUID runId) {
        return jdbcClient.sql("SELECT lease_expires_at FROM runs WHERE id = :id")
                .param("id", runId)
                .query()
                .singleValue();
    }

    private List<String> eventKinds(final UUID runId) {
        return jdbcClient.sql("SELECT kind::text FROM run_events WHERE run_id = :id ORDER BY id")
                .param("id", runId)
                .query(String.class)
                .list();
    }

    private static Decision await(final Future<Decision> future) {
        try {
            return future.get(TASK_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException | ExecutionException | TimeoutException e) {
            throw new IllegalStateException("Decision task failed", e);
        }
    }
}
