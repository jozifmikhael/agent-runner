package dev.agentrunner.controlplane.run;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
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
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.test.web.servlet.client.RestTestClient.ResponseSpec;

import dev.agentrunner.controlplane.run.config.QueueProperties;
import dev.agentrunner.controlplane.run.dto.HeartbeatRequest;
import dev.agentrunner.controlplane.run.dto.HeartbeatResponse;
import dev.agentrunner.controlplane.run.dto.EvaluationRequest;
import dev.agentrunner.controlplane.run.dto.RunCompletionRequest;
import dev.agentrunner.controlplane.run.dto.RunDetailResponse;
import dev.agentrunner.controlplane.run.dto.RunEventRequest;
import dev.agentrunner.controlplane.run.dto.RunRequest;
import dev.agentrunner.controlplane.run.dto.RunResponse;
import dev.agentrunner.controlplane.run.entity.CompletionStatus;
import dev.agentrunner.controlplane.run.entity.RunPriority;
import dev.agentrunner.controlplane.run.entity.RunStage;
import dev.agentrunner.controlplane.run.repository.RunRepository;
import dev.agentrunner.controlplane.support.PostgresContainerConfig;
import dev.agentrunner.controlplane.support.TestApiKeys;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@Import(PostgresContainerConfig.class)
class RunApiIT {

    private static final String WORKER_ID = "worker-1";
    private static final int FIRST_ATTEMPT = 1;
    private static final EvaluationRequest PASSING_EVALUATION =
            new EvaluationRequest(true, 1.0, List.of());
    private static final int STALE_ATTEMPT = 99;

    @Autowired
    private RestTestClient restTestClient;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private RunRepository runRepository;

    @Autowired
    private QueueProperties queueProperties;

    @BeforeEach
    void truncateRuns() {
        jdbcClient.sql("TRUNCATE TABLE run_events, runs").update();
    }

    @Test
    void submitClaimEventCompleteThenGetShowsSucceededAndTheEvents() {
        var created = createRun("do the thing");

        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/claims", WORKER_ID)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.id").isEqualTo(created.id().toString());

        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/events", WORKER_ID, created.id())
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new RunEventRequest(FIRST_ATTEMPT, RunStage.PLAN, "planning"))
                .exchange()
                .expectStatus().isCreated();

        complete(created.id(), FIRST_ATTEMPT);

        restTestClient.get()
                .uri("/api/v1/runs/{runId}", created.id())
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("succeeded")
                .jsonPath("$.finishedAt").exists()
                .jsonPath("$.events.length()").isEqualTo(2)
                .jsonPath("$.events[0].kind").isEqualTo("stage_started")
                .jsonPath("$.events[0].stage").isEqualTo("plan")
                .jsonPath("$.events[1].kind").isEqualTo("completed");
    }

    @Test
    void eventsInTheRunDetailCarryTheirIdsInAscendingOrder() {
        var created = createRun("do the thing");
        claimTheOnlyQueuedRun();
        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/events", WORKER_ID, created.id())
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new RunEventRequest(FIRST_ATTEMPT, RunStage.PLAN, "planning"))
                .exchange()
                .expectStatus().isCreated();
        complete(created.id(), FIRST_ATTEMPT);

        var events = restTestClient.get()
                .uri("/api/v1/runs/{runId}", created.id())
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isOk()
                .expectBody(RunDetailResponse.class)
                .returnResult()
                .getResponseBody()
                .events();

        assertThat(events).hasSize(2);
        assertThat(events.get(0).id()).isPositive();
        assertThat(events.get(1).id()).isGreaterThan(events.get(0).id());
    }

    @Test
    void completingAnAlreadyCompletedRunReturnsConflict() {
        var created = createRun("do the thing");
        claimTheOnlyQueuedRun();
        complete(created.id(), FIRST_ATTEMPT);

        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/completion", WORKER_ID, created.id())
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new RunCompletionRequest(FIRST_ATTEMPT, CompletionStatus.SUCCEEDED,
                        PASSING_EVALUATION))
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void recordingAnEventAfterCompletionReturnsConflict() {
        var created = createRun("do the thing");
        claimTheOnlyQueuedRun();
        complete(created.id(), FIRST_ATTEMPT);

        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/events", WORKER_ID, created.id())
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new RunEventRequest(FIRST_ATTEMPT, RunStage.VERIFY, "too late"))
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void heartbeatExtendsTheLease() {
        var created = createRun("do the thing");
        var claimed = claimTheOnlyQueuedRun();

        var extended = restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/heartbeat", WORKER_ID, created.id())
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new HeartbeatRequest(FIRST_ATTEMPT))
                .exchange()
                .expectStatus().isOk()
                .expectBody(HeartbeatResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(extended.leaseExpiresAt()).isAfter(claimed.leaseExpiresAt());
    }

    @Test
    void heartbeatWithAStaleAttemptReturnsConflict() {
        var created = createRun("do the thing");
        claimTheOnlyQueuedRun();

        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/heartbeat", WORKER_ID, created.id())
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new HeartbeatRequest(STALE_ATTEMPT))
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void eventWithAStaleAttemptReturnsConflict() {
        var created = createRun("do the thing");
        claimTheOnlyQueuedRun();

        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/events", WORKER_ID, created.id())
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new RunEventRequest(STALE_ATTEMPT, RunStage.PLAN, "stale"))
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void completionWithAStaleAttemptReturnsConflict() {
        var created = createRun("do the thing");
        claimTheOnlyQueuedRun();

        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/completion", WORKER_ID, created.id())
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new RunCompletionRequest(STALE_ATTEMPT, CompletionStatus.SUCCEEDED,
                        PASSING_EVALUATION))
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void retryingSubmissionWithTheSameIdempotencyKeyAndTaskReturnsTheExistingRunWithNoNewRow() {
        var idempotencyKey = "retry-key-1";

        var first = submitWithIdempotencyKey("do the thing", idempotencyKey)
                .expectStatus().isCreated()
                .expectBody(RunResponse.class)
                .returnResult()
                .getResponseBody();

        var second = submitWithIdempotencyKey("do the thing", idempotencyKey)
                .expectStatus().isOk()
                .expectBody(RunResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(second.id()).isEqualTo(first.id());
        assertThat(countRunsWithIdempotencyKey(idempotencyKey)).isEqualTo(1L);
    }

    @Test
    void submittingTheSameIdempotencyKeyWithADifferentTaskReturnsUnprocessableEntity() {
        var idempotencyKey = "retry-key-2";
        submitWithIdempotencyKey("do the thing", idempotencyKey).expectStatus().isCreated();

        submitWithIdempotencyKey("do a different thing", idempotencyKey)
                .expectStatus().isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
    }

    @Test
    void submittingWhenTheQueueIsAtMaxDepthReturnsServiceUnavailableWithRetryAfter() {
        for (var i = 0; i < queueProperties.maxDepth(); i++) {
            runRepository.createRun("queued-" + i, RunPriority.NORMAL, List.of());
        }

        restTestClient.post()
                .uri("/api/v1/runs")
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .body(new RunRequest("one too many", null, null))
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
                .expectHeader().valueEquals("Retry-After", "5");

        assertThat(countRuns()).isEqualTo(queueProperties.maxDepth());
    }

    @Test
    void retryingAnExistingIdempotencyKeyReplaysTheRunEvenWhenTheQueueIsFull() {
        var idempotencyKey = "retry-key-full";
        var first = submitWithIdempotencyKey("do the thing", idempotencyKey)
                .expectStatus().isCreated()
                .expectBody(RunResponse.class)
                .returnResult()
                .getResponseBody();
        fillQueueToMaxDepth();

        var replayed = submitWithIdempotencyKey("do the thing", idempotencyKey)
                .expectStatus().isOk()
                .expectBody(RunResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(replayed.id()).isEqualTo(first.id());
    }

    @Test
    void reusingAnIdempotencyKeyForADifferentTaskReturnsUnprocessableEntityEvenWhenTheQueueIsFull() {
        var idempotencyKey = "retry-key-full-conflict";
        submitWithIdempotencyKey("do the thing", idempotencyKey).expectStatus().isCreated();
        fillQueueToMaxDepth();

        submitWithIdempotencyKey("do a different thing", idempotencyKey)
                .expectStatus().isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
    }

    @Test
    void aNewIdempotencyKeyIsRefusedWhenTheQueueIsFull() {
        fillQueueToMaxDepth();

        submitWithIdempotencyKey("do the thing", "brand-new-key")
                .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    private void fillQueueToMaxDepth() {
        var queued = countRuns();
        for (var i = queued; i < queueProperties.maxDepth(); i++) {
            runRepository.createRun("queued-" + i, RunPriority.NORMAL, List.of());
        }
    }

    @Test
    void claimingARunMakesRoomForAnotherSubmission() {
        for (var i = 0; i < queueProperties.maxDepth(); i++) {
            runRepository.createRun("queued-" + i, RunPriority.NORMAL, List.of());
        }
        claimTheOnlyQueuedRun();

        createRun("fits now");
    }

    @Test
    void runRoundTripsTagsAndPriority() {
        postRunJson("{\"task\":\"t\",\"priority\":\"high\",\"tags\":[\"b\",\"a\"]}", null)
                .expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.priority").isEqualTo("high")
                .jsonPath("$.tags[0]").isEqualTo("b")
                .jsonPath("$.tags[1]").isEqualTo("a")
                .jsonPath("$.tags.length()").isEqualTo(2);
        var runId = jdbcClient.sql("SELECT id FROM runs").query(UUID.class).single();

        restTestClient.get()
                .uri("/api/v1/runs/{runId}", runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.priority").isEqualTo("high")
                .jsonPath("$.tags.length()").isEqualTo(2)
                .jsonPath("$.tags[0]").isEqualTo("b")
                .jsonPath("$.tags[1]").isEqualTo("a");
        restTestClient.get()
                .uri("/api/v1/runs")
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.items[0].priority").isEqualTo("high")
                .jsonPath("$.items[0].tags.length()").isEqualTo(2)
                .jsonPath("$.items[0].tags[0]").isEqualTo("b")
                .jsonPath("$.items[0].tags[1]").isEqualTo("a");
        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/claims", WORKER_ID)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.priority").isEqualTo("high")
                .jsonPath("$.tags.length()").isEqualTo(2)
                .jsonPath("$.tags[0]").isEqualTo("b")
                .jsonPath("$.tags[1]").isEqualTo("a");
    }

    @Test
    void omittedPriorityAndTagsDefault() {
        postRunJson("{\"task\":\"t\"}", null)
                .expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.priority").isEqualTo("normal")
                .jsonPath("$.tags.length()").isEqualTo(0);
    }

    @Test
    void replayWithSameTagsAndPriorityReturnsExisting() {
        var body = "{\"task\":\"t\",\"priority\":\"high\",\"tags\":[\"b\",\"a\"]}";
        var first = postRunJson(body, "replay-key")
                .expectStatus().isCreated()
                .expectBody(RunResponse.class)
                .returnResult()
                .getResponseBody();

        var second = postRunJson(body, "replay-key")
                .expectStatus().isOk()
                .expectBody(RunResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(second.id()).isEqualTo(first.id());
        assertThat(second.priority()).isEqualTo(RunPriority.HIGH);
        assertThat(second.tags()).containsExactly("b", "a");
        assertThat(countRunsWithIdempotencyKey("replay-key")).isEqualTo(1L);
    }

    @Test
    void sameKeyDifferentPriorityIsRejected() {
        postRunJson("{\"task\":\"t\"}", "priority-key").expectStatus().isCreated();

        postRunJson("{\"task\":\"t\",\"priority\":\"high\"}", "priority-key")
                .expectStatus().isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT)
                .expectBody()
                .jsonPath("$.type").isEqualTo("urn:agent-runner:problem:idempotency-key-reused");
    }

    @Test
    void sameKeyDifferentPriorityWithTagsIsRejected() {
        postRunJson("{\"task\":\"t\",\"priority\":\"high\",\"tags\":[\"x\"]}",
                "priority-tags-key").expectStatus().isCreated();

        postRunJson("{\"task\":\"t\",\"priority\":\"low\",\"tags\":[\"x\"]}",
                "priority-tags-key")
                .expectStatus().isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT)
                .expectBody()
                .jsonPath("$.type").isEqualTo("urn:agent-runner:problem:idempotency-key-reused");
    }

    @Test
    void sameKeyDifferentTagsIsRejected() {
        postRunJson("{\"task\":\"t\",\"tags\":[\"a\",\"b\"]}", "tags-key")
                .expectStatus().isCreated();

        postRunJson("{\"task\":\"t\",\"tags\":[\"a\",\"c\"]}", "tags-key")
                .expectStatus().isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT)
                .expectBody()
                .jsonPath("$.type").isEqualTo("urn:agent-runner:problem:idempotency-key-reused");
    }

    @Test
    void legacyHashStillReplaysForNormalUntaggedRequest() throws NoSuchAlgorithmException {
        var legacyHash = HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256")
                        .digest("t".getBytes(StandardCharsets.UTF_8)));
        var legacyId = jdbcClient.sql("""
                INSERT INTO runs (task, idempotency_key, request_hash)
                VALUES ('t', 'legacy-1', :requestHash)
                RETURNING id
                """)
                .param("requestHash", legacyHash)
                .query(UUID.class)
                .single();

        postRunJson("{\"task\":\"t\"}", "legacy-1")
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.id").isEqualTo(legacyId.toString());
    }

    private ResponseSpec postRunJson(final String body, final String idempotencyKey) {
        var request = restTestClient.post()
                .uri("/api/v1/runs")
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .contentType(MediaType.APPLICATION_JSON);
        if (idempotencyKey != null) {
            request = request.header("Idempotency-Key", idempotencyKey);
        }

        return request.body(body).exchange();
    }

    private long countRuns() {
        return jdbcClient.sql("SELECT count(*) FROM runs")
                .query(Long.class)
                .single();
    }

    private ResponseSpec submitWithIdempotencyKey(final String task, final String idempotencyKey) {
        return restTestClient.post()
                .uri("/api/v1/runs")
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .header("Idempotency-Key", idempotencyKey)
                .body(new RunRequest(task, null, null))
                .exchange();
    }

    private long countRunsWithIdempotencyKey(final String idempotencyKey) {
        return jdbcClient.sql("SELECT count(*) FROM runs WHERE idempotency_key = :key")
                .param("key", idempotencyKey)
                .query(Long.class)
                .single();
    }

    private RunResponse createRun(final String task) {
        return restTestClient.post()
                .uri("/api/v1/runs")
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .body(new RunRequest(task, null, null))
                .exchange()
                .expectStatus().isCreated()
                .expectBody(RunResponse.class)
                .returnResult()
                .getResponseBody();
    }

    private RunResponse claimTheOnlyQueuedRun() {
        return restTestClient.post()
                .uri("/api/v1/workers/{workerId}/claims", WORKER_ID)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .exchange()
                .expectStatus().isOk()
                .expectBody(RunResponse.class)
                .returnResult()
                .getResponseBody();
    }

    private void complete(final UUID runId, final int attempt) {
        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/completion", WORKER_ID, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new RunCompletionRequest(attempt, CompletionStatus.SUCCEEDED, PASSING_EVALUATION))
                .exchange()
                .expectStatus().isOk();
    }
}
