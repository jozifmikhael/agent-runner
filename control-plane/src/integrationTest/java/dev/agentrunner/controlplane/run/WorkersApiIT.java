package dev.agentrunner.controlplane.run;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient;

import dev.agentrunner.controlplane.run.dto.EvaluationRequest;
import dev.agentrunner.controlplane.run.dto.RunCompletionRequest;
import dev.agentrunner.controlplane.run.dto.RunEventRequest;
import dev.agentrunner.controlplane.run.dto.RunRequest;
import dev.agentrunner.controlplane.run.dto.RunResponse;
import dev.agentrunner.controlplane.run.entity.CompletionStatus;
import dev.agentrunner.controlplane.run.entity.RunStage;
import dev.agentrunner.controlplane.run.entity.WorkerEventKind;
import dev.agentrunner.controlplane.run.service.LeaseSweepService;
import dev.agentrunner.controlplane.support.PostgresContainerConfig;
import dev.agentrunner.controlplane.support.TestApiKeys;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@Import(PostgresContainerConfig.class)
class WorkersApiIT {

    private static final String WORKER_1 = "worker-1";
    private static final String WORKER_2 = "worker-2";
    private static final long DEFAULT_STATS_WINDOW_SECONDS = 86_400;
    private static final int FIRST_ATTEMPT = 1;
    private static final int SECOND_ATTEMPT = 2;
    private static final EvaluationRequest PASSING = new EvaluationRequest(true, 1.0, List.of());

    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    @Autowired
    private RestTestClient restTestClient;

    @Autowired
    private LeaseSweepService leaseSweepService;

    @Autowired
    private JdbcClient jdbcClient;

    @BeforeEach
    void truncateTables() {
        jdbcClient.sql("TRUNCATE TABLE run_events, runs, worker_presence").update();
    }

    @Test
    void idleWorkerAfterClaimIsIdle() {
        claim(WORKER_1, 0).expectStatus().isNoContent();

        var list = listWorkers();
        var worker = worker(list, WORKER_1);

        assertThat(worker.get("state").asString()).isEqualTo("idle");
        assertThat(worker.get("currentRunId").isNull()).isTrue();
        var lastSeenAt = Instant.parse(worker.get("lastSeenAt").asString());
        assertThat(lastSeenAt).isBeforeOrEqualTo(Instant.parse(list.get("generatedAt").asString()));
        assertThat(list.get("statsWindowSeconds").asLong()).isEqualTo(DEFAULT_STATS_WINDOW_SECONDS);
    }

    @Test
    void workerHoldingARunIsBusyWithRunAndStage() {
        var runId = submit();
        claim(WORKER_1, 0).expectStatus().isOk();
        postEvent(WORKER_1, runId, FIRST_ATTEMPT, WorkerEventKind.STAGE_STARTED).expectStatus()
                .isCreated();

        var worker = worker(listWorkers(), WORKER_1);

        assertThat(worker.get("state").asString()).isEqualTo("busy");
        assertThat(worker.get("currentRunId").asString()).isEqualTo(runId.toString());
        assertThat(worker.get("currentStage").asString()).isEqualTo("plan");
    }

    @Test
    void configuredWorkerNeverSeenIsOffline() {
        var worker = worker(listWorkers(), WORKER_2);

        assertThat(worker.get("state").asString()).isEqualTo("offline");
        assertThat(worker.get("configured").asBoolean()).isTrue();
        assertThat(worker.get("lastSeenAt").isNull()).isTrue();
        assertThat(worker.get("completedInWindow").asInt()).isZero();
        assertThat(worker.get("leasesLostInWindow").asInt()).isZero();
    }

    @Test
    void countsCompletedAndLostLeasesInWindow() {
        var runA = submit();
        claim(WORKER_1, 0).expectStatus().isOk();
        complete(WORKER_1, runA, FIRST_ATTEMPT, CompletionStatus.SUCCEEDED, PASSING);
        var runB = submit();
        claim(WORKER_1, 0).expectStatus().isOk();
        complete(WORKER_1, runB, FIRST_ATTEMPT, CompletionStatus.FAILED, null);
        var runC = submit();
        claim(WORKER_1, 0).expectStatus().isOk();
        lapseAndSweep(runC);
        insertCompletedEvent(runA, WORKER_1, "25 hours");
        claim(WORKER_2, 0).expectStatus().isOk();
        complete(WORKER_2, runC, SECOND_ATTEMPT, CompletionStatus.FAILED, null);

        var list = listWorkers();

        assertThat(worker(list, WORKER_1).get("completedInWindow").asInt()).isEqualTo(2);
        assertThat(worker(list, WORKER_1).get("leasesLostInWindow").asInt()).isEqualTo(1);
        assertThat(worker(list, WORKER_2).get("completedInWindow").asInt()).isEqualTo(1);
        assertThat(worker(list, WORKER_2).get("leasesLostInWindow").asInt()).isZero();
    }

    @Test
    void workerKeyCannotListWorkers() {
        restTestClient.get()
                .uri("/api/v1/runs/workers")
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_1))
                .exchange()
                .expectStatus().isForbidden()
                .expectBody()
                .jsonPath("$.type").isEqualTo("urn:agent-runner:problem:forbidden");
    }

    @Test
    void silentWorkerHoldingARunIsOfflineWithItsRun() {
        var runId = submit();
        claim(WORKER_1, 0).expectStatus().isOk();
        jdbcClient.sql("UPDATE worker_presence SET last_seen_at = now() - interval '2 minutes' "
                + "WHERE worker_id = :workerId")
                .param("workerId", WORKER_1)
                .update();

        var worker = worker(listWorkers(), WORKER_1);

        assertThat(worker.get("state").asString()).isEqualTo("offline");
        assertThat(worker.get("currentRunId").asString()).isEqualTo(runId.toString());
    }

    @Test
    void refusedWorkerRequestRecordsNoPresence() {
        var statuses = List.of(
                restTestClient.post()
                        .uri("/api/v1/workers/{workerId}/claims?waitSeconds=0", WORKER_1)
                        .exchange()
                        .returnResult(String.class).getStatus(),
                restTestClient.post()
                        .uri("/api/v1/workers/{workerId}/claims?waitSeconds=0", WORKER_2)
                        .header(HttpHeaders.AUTHORIZATION,
                                TestApiKeys.workerAuthorization(WORKER_1))
                        .exchange()
                        .returnResult(String.class).getStatus(),
                restTestClient.post()
                        .uri("/api/v1/workers/{workerId}/claims?waitSeconds=0", WORKER_1)
                        .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                        .exchange()
                        .returnResult(String.class).getStatus());

        var rows = jdbcClient.sql("SELECT count(*) FROM worker_presence")
                .query(Long.class)
                .single();

        assertThat(rows).isZero();
        assertThat(statuses).containsExactly(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN,
                HttpStatus.FORBIDDEN);
    }

    @Test
    void stateIsDerivedFromStoredLastSeen() {
        jdbcClient.sql("INSERT INTO worker_presence (worker_id, last_seen_at) "
                + "VALUES (:workerId, now() - interval '10 seconds')")
                .param("workerId", WORKER_1)
                .update();
        var stored = jdbcClient.sql("SELECT last_seen_at FROM worker_presence")
                .query(Instant.class)
                .single();

        var worker = worker(listWorkers(), WORKER_1);

        assertThat(worker.get("state").asString()).isEqualTo("idle");
        assertThat(Instant.parse(worker.get("lastSeenAt").asString())).isEqualTo(stored);
    }

    @Test
    void presenceWithoutConfiguredKeyIsListedUnconfigured() {
        jdbcClient.sql("INSERT INTO worker_presence (worker_id, last_seen_at) "
                + "VALUES ('retired-worker', now())")
                .update();

        var workers = listWorkers().get("workers");
        var ids = workers.valueStream().map((w) -> w.get("workerId").asString()).toList();

        assertThat(ids).containsExactly("contract-worker", "e2e-worker", "retired-worker",
                WORKER_1, WORKER_2);
        assertThat(worker(listWorkers(), "retired-worker").get("configured").asBoolean())
                .isFalse();
    }

    private JsonNode listWorkers() {
        var body = restTestClient.get()
                .uri("/api/v1/runs/workers")
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();

        return jsonMapper.readTree(body);
    }

    private static JsonNode worker(final JsonNode list, final String workerId) {
        return list.get("workers")
                .valueStream()
                .filter((worker) -> worker.get("workerId").asString().equals(workerId))
                .findFirst()
                .orElseThrow();
    }

    private void lapseAndSweep(final UUID runId) {
        jdbcClient.sql("UPDATE runs SET lease_expires_at = now() - interval '1 second' "
                + "WHERE id = :id")
                .param("id", runId)
                .update();
        leaseSweepService.sweepExpiredLeases();
    }

    private void insertCompletedEvent(final UUID runId, final String workerId,
            final String age) {
        jdbcClient.sql("""
                INSERT INTO run_events (run_id, kind, attempt, worker_id, created_at)
                VALUES (:runId, 'COMPLETED', 1, :workerId, now() - CAST(:age AS interval))
                """)
                .param("runId", runId)
                .param("workerId", workerId)
                .param("age", age)
                .update();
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

    private RestTestClient.ResponseSpec claim(final String workerId, final int waitSeconds) {
        return restTestClient.post()
                .uri("/api/v1/workers/{workerId}/claims?waitSeconds={waitSeconds}", workerId,
                        waitSeconds)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(workerId))
                .exchange();
    }

    private RestTestClient.ResponseSpec postEvent(final String workerId, final UUID runId,
            final int attempt, final WorkerEventKind kind) {
        return restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/events", workerId, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(workerId))
                .body(new RunEventRequest(attempt, kind, RunStage.PLAN, null, null, null))
                .exchange();
    }

    private void complete(final String workerId, final UUID runId, final int attempt,
            final CompletionStatus status, final EvaluationRequest evaluation) {
        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/completion", workerId, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(workerId))
                .body(new RunCompletionRequest(attempt, status, evaluation))
                .exchange()
                .expectStatus().isOk();
    }
}
