package dev.agentrunner.controlplane.run;

import static org.assertj.core.api.Assertions.assertThat;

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

import dev.agentrunner.controlplane.run.dto.RunCompletionRequest;
import dev.agentrunner.controlplane.run.dto.RunEventRequest;
import dev.agentrunner.controlplane.run.dto.RunRequest;
import dev.agentrunner.controlplane.run.dto.RunResponse;
import dev.agentrunner.controlplane.run.dto.StageUsageRequest;
import dev.agentrunner.controlplane.run.entity.CompletionStatus;
import dev.agentrunner.controlplane.run.entity.RunStage;
import dev.agentrunner.controlplane.run.entity.WorkerEventKind;
import dev.agentrunner.controlplane.run.service.LeaseSweepService;
import dev.agentrunner.controlplane.support.PostgresContainerConfig;
import dev.agentrunner.controlplane.support.TestApiKeys;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@Import(PostgresContainerConfig.class)
class RunOutputUsageIT {

    private static final String WORKER_ID = "worker-1";
    private static final int FIRST_ATTEMPT = 1;
    private static final int SECOND_ATTEMPT = 2;
    private static final int STALE_ATTEMPT = 99;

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
    void twoStageCompletedEventsMakeTheRunUsageTheirSum() {
        var runId = submitAndClaim();
        postStageCompleted(runId, FIRST_ATTEMPT, RunStage.PLAN, "the plan", usage(10, 20, 30, 40));
        postStageCompleted(runId, FIRST_ATTEMPT, RunStage.IMPLEMENT, "the code", usage(1, 2, 3, 4));

        restTestClient.get()
                .uri("/api/v1/runs/{runId}", runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.usage.inputTokens").isEqualTo(11)
                .jsonPath("$.usage.outputTokens").isEqualTo(22)
                .jsonPath("$.usage.cacheReadInputTokens").isEqualTo(33)
                .jsonPath("$.usage.cacheCreationInputTokens").isEqualTo(44)
                .jsonPath("$.events[0].kind").isEqualTo("stage_completed")
                .jsonPath("$.events[0].output").isEqualTo("the plan")
                .jsonPath("$.events[0].usage.model").isEqualTo("test-model");
    }

    // Tokens spent by an attempt that lost its lease were still spent, so the total covers them.
    @Test
    void runUsageTotalCoversEveryAttemptNotOnlyTheCurrentOne() {
        var runId = submitAndClaim();
        postStageCompleted(runId, FIRST_ATTEMPT, RunStage.PLAN, "first", usage(10, 20, 30, 40));
        jdbcClient.sql("UPDATE runs SET lease_expires_at = now() - interval '1 second' "
                + "WHERE id = :id")
                .param("id", runId)
                .update();
        leaseSweepService.sweepExpiredLeases();
        claim();
        postStageCompleted(runId, SECOND_ATTEMPT, RunStage.PLAN, "second", usage(1, 2, 3, 4));

        restTestClient.get()
                .uri("/api/v1/runs/{runId}", runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.usage.inputTokens").isEqualTo(11)
                .jsonPath("$.usage.outputTokens").isEqualTo(22)
                .jsonPath("$.usage.cacheReadInputTokens").isEqualTo(33)
                .jsonPath("$.usage.cacheCreationInputTokens").isEqualTo(44);
    }

    @Test
    void runDetailWithNoUsageReportsUsageAsNull() {
        var runId = submitAndClaim();
        postEvent(new RunEventRequest(FIRST_ATTEMPT, RunStage.PLAN, "planning"), runId)
                .expectStatus().isCreated();

        restTestClient.get()
                .uri("/api/v1/runs/{runId}", runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.usage").isEmpty()
                .jsonPath("$.result").isEmpty()
                .jsonPath("$.events[0].usage").isEmpty();
    }

    @Test
    void completionResultAndMessageAppearOnTheDetailAndTheCompletedEvent() {
        var runId = submitAndClaim();

        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/completion", WORKER_ID, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new RunCompletionRequest(FIRST_ATTEMPT, CompletionStatus.FAILED,
                        "verification failed", "the final answer", null))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.result").doesNotExist();

        restTestClient.get()
                .uri("/api/v1/runs/{runId}", runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.result").isEqualTo("the final answer")
                .jsonPath("$.finishedAt").exists()
                .jsonPath("$.events[0].kind").isEqualTo("completed")
                .jsonPath("$.events[0].message").isEqualTo("verification failed");
    }

    @Test
    void eventResponseCarriesUsageButNoOutput() {
        var runId = submitAndClaim();

        postEvent(stageCompleted(FIRST_ATTEMPT, RunStage.PLAN, "secret plan", usage(1, 2, 3, 4)),
                runId)
                .expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.usage.inputTokens").isEqualTo(1)
                .jsonPath("$.output").doesNotExist();
    }

    @Test
    void stageCompletedWithAStaleAttemptReturnsConflictAndWritesNoRow() {
        var runId = submitAndClaim();

        postEvent(stageCompleted(STALE_ATTEMPT, RunStage.PLAN, "stale", usage(1, 1, 1, 1)), runId)
                .expectStatus().isEqualTo(HttpStatus.CONFLICT);

        var rows = jdbcClient.sql("SELECT count(*) FROM run_events")
                .query(Long.class)
                .single();
        assertThat(rows).isZero();
    }

    private RunEventRequest stageCompleted(final int attempt, final RunStage stage,
            final String output, final StageUsageRequest usage) {
        return new RunEventRequest(attempt, WorkerEventKind.STAGE_COMPLETED, stage, null, output,
                usage);
    }

    private StageUsageRequest usage(final int input, final int output, final int cacheRead,
            final int cacheCreation) {
        return new StageUsageRequest("test-model", input, output, cacheRead, cacheCreation);
    }

    private void postStageCompleted(final UUID runId, final int attempt, final RunStage stage,
            final String output, final StageUsageRequest usage) {
        postEvent(stageCompleted(attempt, stage, output, usage), runId)
                .expectStatus().isCreated();
    }

    private RestTestClient.ResponseSpec postEvent(final RunEventRequest request,
            final UUID runId) {
        return restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/events", WORKER_ID, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(request)
                .exchange();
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
        claim();

        return created.id();
    }

    private void claim() {
        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/claims", WORKER_ID)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .exchange()
                .expectStatus().isOk();
    }
}
