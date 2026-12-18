package dev.agentrunner.controlplane.run;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import dev.agentrunner.controlplane.run.dto.RunCompletionRequest;
import dev.agentrunner.controlplane.run.dto.RunDecisionRequest;
import dev.agentrunner.controlplane.run.dto.RunEventRequest;
import dev.agentrunner.controlplane.run.dto.RunRequest;
import dev.agentrunner.controlplane.run.dto.RunResponse;
import dev.agentrunner.controlplane.run.entity.CompletionStatus;
import dev.agentrunner.controlplane.run.entity.Decision;
import dev.agentrunner.controlplane.run.entity.RunStage;
import dev.agentrunner.controlplane.run.entity.WorkerEventKind;
import dev.agentrunner.controlplane.run.service.LeaseSweepService;
import dev.agentrunner.controlplane.support.PostgresContainerConfig;
import dev.agentrunner.controlplane.support.TestApiKeys;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@Import(PostgresContainerConfig.class)
class RunEventAttributionIT {

    private static final String WORKER_1 = "worker-1";
    private static final String WORKER_2 = "worker-2";
    private static final int FIRST_ATTEMPT = 1;
    private static final int SECOND_ATTEMPT = 2;
    private static final int MAX_ATTEMPTS = 3;
    private static final String ATTRIBUTED = "worker_events_are_attributed";

    @Autowired
    private RestTestClient restTestClient;

    @Autowired
    private LeaseSweepService leaseSweepService;

    @Autowired
    private JdbcClient jdbcClient;

    @BeforeEach
    void truncateRuns() {
        jdbcClient.sql("TRUNCATE TABLE run_events, runs").update();
    }

    @Test
    void stageEventsCarryTheClaimedAttemptAndWorker() {
        var runId = submit();
        claim(WORKER_1);
        postEvent(WORKER_1, runId, FIRST_ATTEMPT, WorkerEventKind.STAGE_STARTED).expectStatus()
                .isCreated();
        lapseAndSweep(runId);
        claim(WORKER_2);

        postEvent(WORKER_2, runId, SECOND_ATTEMPT, WorkerEventKind.STAGE_STARTED).expectStatus()
                .isCreated();
        postEvent(WORKER_2, runId, SECOND_ATTEMPT, WorkerEventKind.STAGE_COMPLETED).expectStatus()
                .isCreated();

        assertThat(events(runId)).containsExactly(
                "stage_started,1,worker-1", "lease_expired,1,worker-1",
                "stage_started,2,worker-2", "stage_completed,2,worker-2");
    }

    @Test
    void completionAndGateHeldEventsCarryAttemptAndWorker() {
        var passing = submit();
        claim(WORKER_1);
        complete(WORKER_1, passing, 1.0, true);
        var held = submit();
        claim(WORKER_2);
        complete(WORKER_2, held, 0.2, false);

        assertThat(events(passing)).containsExactly("completed,1,worker-1");
        assertThat(events(held)).containsExactly("completed,1,worker-2",
                "gate_held,1,worker-2");
    }

    @Test
    void decisionEventHasNoAttemptOrWorker() throws Exception {
        var runId = submit();
        claim(WORKER_2);
        complete(WORKER_2, runId, 0.2, false);

        restTestClient.post()
                .uri("/api/v1/runs/{runId}/decision", runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .body(new RunDecisionRequest(Decision.APPROVED, "reviewer", null))
                .exchange()
                .expectStatus().isOk();

        assertThat(events(runId)).containsExactly("completed,1,worker-2",
                "gate_held,1,worker-2", "approved,null,null");
        var approved = detail(runId).get("events").get(2);
        assertThat(approved.has("attempt")).isTrue();
        assertThat(approved.has("workerId")).isTrue();
    }

    @Test
    void staleAttemptEventWritesNothing() {
        var runId = submit();
        claim(WORKER_1);
        lapseAndSweep(runId);
        claim(WORKER_2);

        postEvent(WORKER_1, runId, FIRST_ATTEMPT, WorkerEventKind.STAGE_STARTED).expectStatus()
                .isEqualTo(HttpStatus.CONFLICT);

        assertThat(events(runId)).containsExactly("lease_expired,1,worker-1");
    }

    @Test
    void leaseExpiredOnRequeueKeepsTheExpiredWorker() {
        var runId = submit();
        claim(WORKER_1);

        lapseAndSweep(runId);

        var run = detail(runId);
        assertThat(run.get("status").asString()).isEqualTo("queued");
        assertThat(run.get("workerId").isNull()).isTrue();
        assertThat(events(runId)).containsExactly("lease_expired,1,worker-1");
    }

    @Test
    void leaseExpiredAtMaxAttemptsKeepsWorkerAndAttempt() {
        var runId = submit();
        claim(WORKER_1);
        jdbcClient.sql("UPDATE runs SET attempt = :attempt WHERE id = :id")
                .param("attempt", MAX_ATTEMPTS)
                .param("id", runId)
                .update();

        lapseAndSweep(runId);

        assertThat(detail(runId).get("status").asString()).isEqualTo("failed");
        assertThat(events(runId)).containsExactly("lease_expired,3,worker-1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"STAGE_STARTED", "STAGE_COMPLETED", "COMPLETED", "GATE_HELD",
            "LEASE_EXPIRED"})
    void attributionConstraintRefusesAWorkerEventWithoutAttempt(final String kind) {
        var runId = insertRun();

        assertThatThrownBy(() -> insertEvent(runId, kind, null, WORKER_1))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining(ATTRIBUTED);
    }

    @Test
    void attributionConstraintRefusesAWorkerEventWithoutWorker() {
        var runId = insertRun();

        assertThatThrownBy(() -> insertEvent(runId, "STAGE_STARTED", FIRST_ATTEMPT, null))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining(ATTRIBUTED);
    }

    @Test
    void attemptConstraintRefusesZero() {
        var runId = insertRun();

        assertThatThrownBy(() -> insertEvent(runId, "STAGE_STARTED", 0, WORKER_1))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("run_events_attempt_positive");
    }

    private UUID insertRun() {
        return jdbcClient.sql("INSERT INTO runs (task) VALUES ('t') RETURNING id")
                .query(UUID.class)
                .single();
    }

    private void insertEvent(final UUID runId, final String kind, final Integer attempt,
            final String workerId) {
        jdbcClient.sql("""
                INSERT INTO run_events (run_id, kind, attempt, worker_id)
                VALUES (:runId, :kind::run_event_kind, :attempt, :workerId)
                """)
                .param("runId", runId)
                .param("kind", kind)
                .param("attempt", attempt)
                .param("workerId", workerId)
                .update();
    }

    private void lapseAndSweep(final UUID runId) {
        jdbcClient.sql("UPDATE runs SET lease_expires_at = now() - interval '1 second' "
                + "WHERE id = :id")
                .param("id", runId)
                .update();
        leaseSweepService.sweepExpiredLeases();
    }

    private tools.jackson.databind.JsonNode detail(final UUID runId) {
        var body = restTestClient.get()
                .uri("/api/v1/runs/{runId}", runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();
        return JsonMapper.builder().build().readTree(body);
    }

    // "kind,attempt,workerId" per event, in order, read from the JSON the client sees.
    private List<String> events(final UUID runId) {
        var rows = new ArrayList<String>();
        for (var event : detail(runId).get("events")) {
            rows.add(event.get("kind").asString() + "," + nullable(event.get("attempt")) + ","
                    + nullable(event.get("workerId")));
        }
        return rows;
    }

    private String nullable(final tools.jackson.databind.JsonNode value) {
        return value.isNull() ? "null" : value.asString();
    }

    private RestTestClient.ResponseSpec postEvent(final String workerId, final UUID runId,
            final int attempt, final WorkerEventKind kind) {
        return restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/events", workerId, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(workerId))
                .body(new RunEventRequest(attempt, kind, RunStage.PLAN, null, null, null))
                .exchange();
    }

    private void complete(final String workerId, final UUID runId, final double score,
            final boolean passed) {
        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/completion", workerId, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(workerId))
                .body(new RunCompletionRequest(FIRST_ATTEMPT, CompletionStatus.SUCCEEDED,
                        new EvaluationRequest(passed, score, List.of())))
                .exchange()
                .expectStatus().isOk();
    }

    private UUID submit() {
        return restTestClient.post()
                .uri("/api/v1/runs")
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .body(new RunRequest("do the thing", null, null))
                .exchange()
                .expectStatus().isCreated()
                .expectBody(RunResponse.class)
                .returnResult()
                .getResponseBody()
                .id();
    }

    private void claim(final String workerId) {
        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/claims", workerId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(workerId))
                .exchange()
                .expectStatus().isOk();
    }
}
