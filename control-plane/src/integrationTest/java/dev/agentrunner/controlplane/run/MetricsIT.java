package dev.agentrunner.controlplane.run;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient;

import dev.agentrunner.controlplane.run.dto.EvaluationRequest;
import dev.agentrunner.controlplane.run.dto.RunCompletionRequest;
import dev.agentrunner.controlplane.run.dto.RunEventRequest;
import dev.agentrunner.controlplane.run.dto.RunRequest;
import dev.agentrunner.controlplane.run.dto.RunResponse;
import dev.agentrunner.controlplane.run.dto.StageUsageRequest;
import dev.agentrunner.controlplane.run.entity.CompletionStatus;
import dev.agentrunner.controlplane.run.entity.RunStage;
import dev.agentrunner.controlplane.run.entity.WorkerEventKind;
import dev.agentrunner.controlplane.run.metrics.RunMetricsRefresher;
import dev.agentrunner.controlplane.run.service.LeaseSweepService;
import dev.agentrunner.controlplane.support.PostgresContainerConfig;
import dev.agentrunner.controlplane.support.TestApiKeys;

// Counters live in the shared application context and are never reset, so each test reads the
// series before acting and asserts the delta.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@Import(PostgresContainerConfig.class)
class MetricsIT {

    private static final String WORKER_ID = "worker-1";
    private static final int FIRST_ATTEMPT = 1;
    private static final String SCRAPE_PATH = "/actuator/prometheus";
    private static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";

    private static final String SUBMITTED = "agent_runner_runs_submitted_total";
    private static final String FINISHED_SUCCEEDED =
            "agent_runner_runs_finished_total{status=\"succeeded\"}";
    private static final String FINISHED_CANCELLED =
            "agent_runner_runs_finished_total{status=\"cancelled\"}";
    private static final String CLAIMED = "agent_runner_claim_wait_seconds_count{result=\"claimed\"}";
    private static final String EMPTY = "agent_runner_claim_wait_seconds_count{result=\"empty\"}";
    private static final String AWAITING = "agent_runner_runs_awaiting_approval";
    private static final String REQUEUED =
            "agent_runner_lease_expirations_total{outcome=\"requeued\"}";

    @LocalManagementPort
    private int managementPort;

    @LocalServerPort
    private int serverPort;

    @Autowired
    private RestTestClient restTestClient;

    @Autowired
    private RunMetricsRefresher refresher;

    @Autowired
    private LeaseSweepService leaseSweepService;

    @Autowired
    private JdbcClient jdbcClient;

    @BeforeEach
    void truncateRuns() {
        jdbcClient.sql("TRUNCATE TABLE run_events, runs").update();
    }

    @Test
    void submitIncrementsSubmitted() {
        var before = series(SUBMITTED);

        submit(null);

        assertThat(series(SUBMITTED)).isEqualTo(before + 1);
    }

    @Test
    void idempotentReplayDoesNotIncrement() {
        var key = "metrics-" + UUID.randomUUID();
        submit(key);
        var before = series(SUBMITTED);

        submit(key);

        assertThat(series(SUBMITTED)).isEqualTo(before);
    }

    @Test
    void claimRecordsClaimedAndEmpty() {
        submit(null);
        submit(null);
        var claimedBefore = series(CLAIMED);
        var emptyBefore = series(EMPTY);

        claim(200);
        claim(200);
        claim(204);

        // Two claimed against one empty, so swapping the two results cannot pass.
        assertThat(series(CLAIMED)).isEqualTo(claimedBefore + 2);
        assertThat(series(EMPTY)).isEqualTo(emptyBefore + 1);
    }

    @Test
    void succeededCompletionIncrementsFinished() {
        var runId = submitAndClaim();
        var before = series(FINISHED_SUCCEEDED);

        complete(runId, new EvaluationRequest(true, 1.0, List.of()));

        assertThat(series(FINISHED_SUCCEEDED)).isEqualTo(before + 1);
    }

    @Test
    void cancelCountsAsFinishedCancelled() {
        var runId = submit(null);
        var before = series(FINISHED_CANCELLED);

        restTestClient.post()
                .uri("/api/v1/runs/{runId}/cancel", runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isOk();

        assertThat(series(FINISHED_CANCELLED)).isEqualTo(before + 1);
    }

    @Test
    void heldRunShowsInAwaitingApprovalGaugeAfterRefresh() {
        var runId = submitAndClaim();
        var finishedBefore = series(FINISHED_SUCCEEDED);

        complete(runId, new EvaluationRequest(true, 0.5, List.of()));
        refresher.refresh();

        assertThat(series(AWAITING)).isEqualTo(1.0);
        assertThat(series(FINISHED_SUCCEEDED)).isEqualTo(finishedBefore);
    }

    @Test
    void eventUsageIncrementsTokensByModelAndKind() {
        var runId = submitAndClaim();
        var input = "agent_runner_llm_tokens_total{kind=\"input\",model=\"metrics-it-model\"}";
        var output = "agent_runner_llm_tokens_total{kind=\"output\",model=\"metrics-it-model\"}";
        var inputBefore = series(input);
        var outputBefore = series(output);

        postUsage(runId, "metrics-it-model", 11, 7);

        assertThat(series(input)).isEqualTo(inputBefore + 11);
        assertThat(series(output)).isEqualTo(outputBefore + 7);
    }

    @Test
    void leaseSweepIncrementsExpirations() {
        var runId = submitAndClaim();
        jdbcClient.sql("UPDATE runs SET lease_expires_at = now() - interval '1 second' "
                + "WHERE id = :id")
                .param("id", runId)
                .update();
        var before = series(REQUEUED);

        leaseSweepService.sweepExpiredLeases();

        assertThat(series(REQUEUED)).isEqualTo(before + 1);
    }

    @Test
    void scrapeContainsNoRunIdOrWorkerId() {
        var runId = submitAndClaim();
        postUsage(runId, "metrics-it-model", 1, 1);
        complete(runId, new EvaluationRequest(true, 1.0, List.of()));
        refresher.refresh();

        var scrape = scrape();

        assertThat(scrape).contains(SUBMITTED);
        assertThat(scrape).doesNotContain(runId.toString());
        assertThat(scrape).doesNotContain(WORKER_ID);
    }

    @Test
    void prometheusIsNotServedOnTheApiPort() {
        var status = restTestClient.get()
                .uri("http://127.0.0.1:" + serverPort + SCRAPE_PATH)
                .exchange()
                .returnResult(String.class)
                .getStatus()
                .value();

        assertThat(status).isEqualTo(404);
    }

    private double series(final String series) {
        return scrape().lines()
                .filter((line) -> line.startsWith(series + " "))
                .map((line) -> Double.parseDouble(line.substring(line.lastIndexOf(' ') + 1)))
                .findFirst()
                .orElse(0.0);
    }

    private String scrape() {
        return restTestClient.get()
                .uri("http://127.0.0.1:" + managementPort + SCRAPE_PATH)
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();
    }

    private UUID submit(final String idempotencyKey) {
        var request = restTestClient.post()
                .uri("/api/v1/runs")
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization());
        if (idempotencyKey != null) {
            request = request.header(IDEMPOTENCY_KEY_HEADER, idempotencyKey);
        }

        return request.body(new RunRequest("do the thing", null, null))
                .exchange()
                .expectBody(RunResponse.class)
                .returnResult()
                .getResponseBody()
                .id();
    }

    private UUID submitAndClaim() {
        var runId = submit(null);
        claim(200);

        return runId;
    }

    private void claim(final int expectedStatus) {
        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/claims", WORKER_ID)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .exchange()
                .expectStatus().isEqualTo(expectedStatus);
    }

    private void postUsage(final UUID runId, final String model, final int input,
            final int output) {
        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/events", WORKER_ID, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new RunEventRequest(FIRST_ATTEMPT, WorkerEventKind.STAGE_COMPLETED,
                        RunStage.PLAN, null, "out",
                        new StageUsageRequest(model, input, output, 0, 0)))
                .exchange()
                .expectStatus().isCreated();
    }

    private void complete(final UUID runId, final EvaluationRequest evaluation) {
        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/completion", WORKER_ID, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new RunCompletionRequest(FIRST_ATTEMPT, CompletionStatus.SUCCEEDED,
                        evaluation))
                .exchange()
                .expectStatus().isOk();
    }
}
