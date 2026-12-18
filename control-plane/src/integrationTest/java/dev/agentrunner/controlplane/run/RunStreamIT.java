package dev.agentrunner.controlplane.run;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient;

import dev.agentrunner.controlplane.run.dto.HeartbeatRequest;
import dev.agentrunner.controlplane.run.dto.EvaluationRequest;
import dev.agentrunner.controlplane.run.dto.RunCompletionRequest;
import dev.agentrunner.controlplane.run.dto.RunDecisionRequest;
import dev.agentrunner.controlplane.run.dto.RunEventRequest;
import dev.agentrunner.controlplane.run.dto.RunEventResponse;
import dev.agentrunner.controlplane.run.dto.RunRequest;
import dev.agentrunner.controlplane.run.dto.RunResponse;
import dev.agentrunner.controlplane.run.dto.StageUsageRequest;
import dev.agentrunner.controlplane.run.entity.CompletionStatus;
import dev.agentrunner.controlplane.run.entity.Decision;
import dev.agentrunner.controlplane.run.entity.RunStage;
import dev.agentrunner.controlplane.run.entity.RunStatus;
import dev.agentrunner.controlplane.run.entity.WorkerEventKind;
import dev.agentrunner.controlplane.run.service.LeaseSweepService;
import dev.agentrunner.controlplane.run.service.RunStreamBroadcaster;
import dev.agentrunner.controlplane.support.PostgresContainerConfig;
import dev.agentrunner.controlplane.support.SseTestClient;
import dev.agentrunner.controlplane.support.SseTestClient.Message;
import dev.agentrunner.controlplane.support.TestApiKeys;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@Import(PostgresContainerConfig.class)
class RunStreamIT {

    private static final String WORKER_ID = "worker-1";
    private static final int FIRST_ATTEMPT = 1;
    private static final EvaluationRequest PASSING_EVALUATION =
            new EvaluationRequest(true, 1.0, List.of());
    private static final Duration DELIVERY_BOUND = Duration.ofSeconds(2);
    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(10);

    @LocalServerPort
    private int port;

    @Autowired
    private RestTestClient restTestClient;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private RunStreamBroadcaster broadcaster;

    @Autowired
    private LeaseSweepService leaseSweepService;

    private SseTestClient stream;

    @BeforeEach
    void truncateRunsAndConnect() throws Exception {
        jdbcClient.sql("TRUNCATE TABLE run_events, runs").update();
        // Clients closed by earlier tests are only noticed on the server when a write to them
        // fails, which the keep-alive forces within one interval.
        Awaitility.await().atMost(TEST_TIMEOUT).until(() -> broadcaster.emitterCount() == 0);
        stream = connect();
    }

    @AfterEach
    void disconnect() {
        stream.close();
    }

    @Test
    void aNewClientIsToldItIsConnectedBeforeAnythingChanges() throws Exception {
        var message = stream.await((candidate) -> true, DELIVERY_BOUND);

        assertThat(message).isEqualTo(new Message(SseTestClient.COMMENT, "connected"));
    }

    @Test
    void aSubmitIsStreamedAsARunEventWithinTwoSeconds() throws Exception {
        var created = submit("do the thing");

        var message = stream.await(isRunEventFor(created.id()), DELIVERY_BOUND);

        assertThat(message.event()).isEqualTo("run");
        var streamed = message.dataAs(RunResponse.class);
        assertThat(streamed.status()).isEqualTo(RunStatus.QUEUED);
        assertThat(streamed.task()).isEqualTo("do the thing");
    }

    @Test
    void anEventPostedByAWorkerIsStreamedAsARunEventCarryingTheRunIdAndEventId()
            throws Exception {
        var created = submit("do the thing");
        claim();

        postEvent(created.id(), RunStage.PLAN, "planning");

        var message = stream.await(
                (candidate) -> candidate.event().equals("run-event")
                        && candidate.dataAs(RunEventResponse.class).stage() == RunStage.PLAN,
                DELIVERY_BOUND);
        var streamed = message.dataAs(RunEventResponse.class);
        assertThat(streamed.runId()).isEqualTo(created.id());
        assertThat(streamed.id()).isPositive();
        assertThat(streamed.message()).isEqualTo("planning");
    }

    @Test
    void streamedEventCarriesAttemptAndWorker() throws Exception {
        var created = submit("do the thing");
        claim();

        postEvent(created.id(), RunStage.PLAN, "planning");

        var message = stream.await(
                (candidate) -> candidate.event().equals("run-event")
                        && candidate.dataAs(RunEventResponse.class).stage() == RunStage.PLAN,
                DELIVERY_BOUND);
        var streamed = message.dataAs(RunEventResponse.class);
        assertThat(streamed.attempt()).isEqualTo(FIRST_ATTEMPT);
        assertThat(streamed.workerId()).isEqualTo(WORKER_ID);
    }

    // Raw JSON on purpose: dataAs(RunEventResponse.class) drops unknown fields, so a leaked
    // output would pass unseen.
    @Test
    void aStageCompletedEventIsStreamedWithUsageButWithoutOutput() throws Exception {
        var created = submit("do the thing");
        claim();
        var event = new RunEventRequest(FIRST_ATTEMPT, WorkerEventKind.STAGE_COMPLETED,
                RunStage.PLAN, null, "secret plan",
                new StageUsageRequest("test-model", 1, 2, 3, 4));
        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/events", WORKER_ID, created.id())
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(event)
                .exchange()
                .expectStatus().isCreated();

        var message = stream.await(
                (candidate) -> candidate.event().equals("run-event")
                        && candidate.data().contains(created.id().toString()),
                DELIVERY_BOUND);

        var json = JsonMapper.builder().build().readTree(message.data());
        assertThat(json.at("/usage/inputTokens").asInt()).isEqualTo(1);
        assertThat(json.has("output")).isFalse();
        assertThat(message.data()).doesNotContain("secret plan");
    }

    @Test
    void aClaimAndACompletionAreStreamedAsRunChanges() throws Exception {
        var created = submit("do the thing");

        claim();
        stream.await(isRunInStatus(created.id(), RunStatus.RUNNING), DELIVERY_BOUND);
        complete(created.id());

        var message = stream.await(isRunInStatus(created.id(), RunStatus.SUCCEEDED),
                DELIVERY_BOUND);
        assertThat(message.dataAs(RunResponse.class).finishedAt()).isNotNull();
    }

    @Test
    void aHeldCompletionStreamsTheStatusAndTheGateHeldEvent() throws Exception {
        var created = submit("do the thing");
        claim();
        stream.await(isRunInStatus(created.id(), RunStatus.RUNNING), DELIVERY_BOUND);

        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/completion", WORKER_ID, created.id())
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new RunCompletionRequest(FIRST_ATTEMPT, CompletionStatus.SUCCEEDED,
                        new EvaluationRequest(false, 0.2, List.of())))
                .exchange()
                .expectStatus().isOk();

        stream.await(isRunInStatus(created.id(), RunStatus.AWAITING_APPROVAL), DELIVERY_BOUND);
        stream.await((message) -> message.event().equals("run-event")
                && message.data().contains("gate_held"), DELIVERY_BOUND);
    }

    @Test
    void aDecisionStreamsTheNewStatusAndTheDecisionEvent() throws Exception {
        var created = submit("do the thing");
        claim();
        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/completion", WORKER_ID, created.id())
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new RunCompletionRequest(FIRST_ATTEMPT, CompletionStatus.SUCCEEDED,
                        new EvaluationRequest(false, 0.2, List.of())))
                .exchange()
                .expectStatus().isOk();
        stream.await(isRunInStatus(created.id(), RunStatus.AWAITING_APPROVAL), DELIVERY_BOUND);

        restTestClient.post()
                .uri("/api/v1/runs/{runId}/decision", created.id())
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .body(new RunDecisionRequest(Decision.APPROVED, "alice", null))
                .exchange()
                .expectStatus().isOk();

        stream.await(isRunInStatus(created.id(), RunStatus.SUCCEEDED), DELIVERY_BOUND);
        stream.await((message) -> message.event().equals("run-event")
                && message.data().contains("approved"), DELIVERY_BOUND);
    }

    @Test
    void aLeaseExpiryRequeueIsStreamedAsARunChange() throws Exception {
        var created = submit("do the thing");
        claim();
        stream.await(isRunInStatus(created.id(), RunStatus.RUNNING), DELIVERY_BOUND);
        jdbcClient.sql("UPDATE runs SET lease_expires_at = now() - interval '1 second' "
                + "WHERE id = :id")
                .param("id", created.id())
                .update();

        leaseSweepService.sweepExpiredLeases();

        stream.await(isRunInStatus(created.id(), RunStatus.QUEUED), DELIVERY_BOUND);
    }

    // A notification is only a hint and the row is read when it is dispatched, so a run message
    // may already show a later state than the change that triggered it. What is exact is the
    // count: one message per committed change, so a heartbeat that notified would add one.
    @Test
    void aHeartbeatRenewingTheLeaseIsNotStreamedAsARunChange() throws Exception {
        var created = submit("do the thing");
        claim();
        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/heartbeat", WORKER_ID, created.id())
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new HeartbeatRequest(FIRST_ATTEMPT))
                .exchange()
                .expectStatus().isOk();
        // Delivery is in commit order, so the later event's arrival means everything committed
        // before it, the heartbeat included, has already been delivered.
        postEvent(created.id(), RunStage.PLAN, "planning");
        var received = new ArrayList<Message>();
        stream.await((candidate) -> {
            received.add(candidate);
            return candidate.event().equals("run-event");
        }, DELIVERY_BOUND);

        var runMessages = received.stream()
                .filter((message) -> message.event().equals("run"))
                .toList();
        assertThat(runMessages).as("submit, claim and stage change, but not the heartbeat")
                .hasSize(3);
    }

    @Test
    void aKeepAliveCommentArrivesWithNoChangeAtAll() throws Exception {
        var message = stream.await(
                (candidate) -> candidate.event().equals(SseTestClient.COMMENT)
                        && candidate.data().equals("keep-alive"),
                TEST_TIMEOUT);

        assertThat(message.data()).isEqualTo("keep-alive");
    }

    @Test
    void aDroppedClientIsRemovedWhileTheOtherClientsKeepReceiving() throws Exception {
        try (var survivor = connect()) {
            Awaitility.await().atMost(TEST_TIMEOUT).until(() -> broadcaster.emitterCount() == 2);
            stream.close();

            var created = submit("do the thing");

            survivor.await(isRunEventFor(created.id()), DELIVERY_BOUND);
            Awaitility.await().atMost(TEST_TIMEOUT).until(() -> broadcaster.emitterCount() == 1);
        }
    }

    private SseTestClient connect() throws Exception {
        return SseTestClient.connect(URI.create("http://localhost:" + port + "/api/v1/runs/stream"),
                TestApiKeys.clientAuthorization());
    }

    private static Predicate<Message> isRunEventFor(final UUID runId) {
        return (message) -> message.event().equals("run")
                && message.dataAs(RunResponse.class).id().equals(runId);
    }

    private static Predicate<Message> isRunInStatus(final UUID runId,
            final RunStatus status) {
        return (message) -> message.event().equals("run")
                && message.dataAs(RunResponse.class).id().equals(runId)
                && message.dataAs(RunResponse.class).status() == status;
    }

    private RunResponse submit(final String task) {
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

    private void claim() {
        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/claims", WORKER_ID)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .exchange()
                .expectStatus().isOk();
    }

    private void postEvent(final UUID runId, final RunStage stage, final String message) {
        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/events", WORKER_ID, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new RunEventRequest(FIRST_ATTEMPT, stage, message))
                .exchange()
                .expectStatus().isCreated();
    }

    private void complete(final UUID runId) {
        restTestClient.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/completion", WORKER_ID, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new RunCompletionRequest(FIRST_ATTEMPT, CompletionStatus.SUCCEEDED,
                        PASSING_EVALUATION))
                .exchange()
                .expectStatus().isOk();
    }
}
