package dev.agentrunner.controlplane.run;

import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient;

import dev.agentrunner.controlplane.run.dto.RunCompletionRequest;
import dev.agentrunner.controlplane.run.dto.RunEventRequest;
import dev.agentrunner.controlplane.run.dto.RunRequest;
import dev.agentrunner.controlplane.run.dto.RunResponse;
import dev.agentrunner.controlplane.run.entity.CompletionStatus;
import dev.agentrunner.controlplane.run.entity.RunStage;
import dev.agentrunner.controlplane.support.PostgresContainerConfig;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@Import(PostgresContainerConfig.class)
class RunApiIT {

    private static final String WORKER_ID = "worker-1";

    @Autowired
    private RestTestClient restTestClient;

    @Autowired
    private JdbcClient jdbcClient;

    @BeforeEach
    void truncateRuns() {
        jdbcClient.sql("TRUNCATE TABLE run_events, runs").update();
    }

    @Test
    void submitClaimEventCompleteThenGetShowsSucceededAndTheEvent() {
        var created = createRun("do the thing");

        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/claims", WORKER_ID)
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.id").isEqualTo(created.id().toString());

        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/events", WORKER_ID, created.id())
                .body(new RunEventRequest(RunStage.PLAN, "planning"))
                .exchange()
                .expectStatus().isCreated();

        complete(created.id(), CompletionStatus.SUCCEEDED);

        restTestClient.get()
                .uri("/api/v1/runs/{runId}", created.id())
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("succeeded")
                .jsonPath("$.events.length()").isEqualTo(1)
                .jsonPath("$.events[0].stage").isEqualTo("plan");
    }

    @Test
    void completingAnAlreadyCompletedRunReturnsConflict() {
        var created = createRun("do the thing");
        claimTheOnlyQueuedRun();
        complete(created.id(), CompletionStatus.SUCCEEDED);

        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/completion", WORKER_ID, created.id())
                .body(new RunCompletionRequest(CompletionStatus.SUCCEEDED))
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void recordingAnEventAfterCompletionReturnsConflict() {
        var created = createRun("do the thing");
        claimTheOnlyQueuedRun();
        complete(created.id(), CompletionStatus.SUCCEEDED);

        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/events", WORKER_ID, created.id())
                .body(new RunEventRequest(RunStage.VERIFY, "too late"))
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.CONFLICT);
    }

    private RunResponse createRun(final String task) {
        return restTestClient.post()
                .uri("/api/v1/runs")
                .body(new RunRequest(task))
                .exchange()
                .expectStatus().isCreated()
                .expectBody(RunResponse.class)
                .returnResult()
                .getResponseBody();
    }

    private void claimTheOnlyQueuedRun() {
        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/claims", WORKER_ID)
                .exchange()
                .expectStatus().isOk();
    }

    private void complete(final UUID runId, final CompletionStatus status) {
        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/completion", WORKER_ID, runId)
                .body(new RunCompletionRequest(status))
                .exchange()
                .expectStatus().isOk();
    }
}
