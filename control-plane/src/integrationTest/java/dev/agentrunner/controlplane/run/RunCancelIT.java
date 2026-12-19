package dev.agentrunner.controlplane.run;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient;

import dev.agentrunner.controlplane.run.config.LeaseProperties;
import dev.agentrunner.controlplane.run.dto.EvaluationRequest;
import dev.agentrunner.controlplane.run.dto.HeartbeatRequest;
import dev.agentrunner.controlplane.run.dto.RunCompletionRequest;
import dev.agentrunner.controlplane.run.dto.RunEventRequest;
import dev.agentrunner.controlplane.run.entity.CompletionStatus;
import dev.agentrunner.controlplane.run.entity.Evaluation;
import dev.agentrunner.controlplane.run.entity.RunPriority;
import dev.agentrunner.controlplane.run.entity.RunStage;
import dev.agentrunner.controlplane.run.entity.RunStatus;
import dev.agentrunner.controlplane.run.exception.RunNotCancellableException;
import dev.agentrunner.controlplane.run.exception.RunNotHeldException;
import dev.agentrunner.controlplane.run.repository.RunRepository;
import dev.agentrunner.controlplane.run.service.RunService;
import dev.agentrunner.controlplane.support.PostgresContainerConfig;
import dev.agentrunner.controlplane.support.TestApiKeys;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@Import(PostgresContainerConfig.class)
class RunCancelIT {

    private static final String WORKER_ID = "worker-1";
    private static final String CLIENT_NAME = "test-client";
    private static final int FIRST_ATTEMPT = 1;
    private static final long LEASE_MILLIS = 60_000;
    private static final String CANCEL_URI = "/api/v1/runs/{runId}/cancel";
    private static final String RUN_URI = "/api/v1/runs/{runId}";
    private static final String WORKER_RUN_URI = "/api/v1/workers/{workerId}/runs/{runId}";
    private static final String NOT_CANCELLABLE_TYPE =
            "urn:agent-runner:problem:run-not-cancellable";
    private static final String NOT_HELD_TYPE = "urn:agent-runner:problem:run-not-held";
    private static final int RACE_ROUNDS = 100;
    private static final int CONCURRENT_CANCELS = 8;
    private static final Duration TASK_TIMEOUT = Duration.ofSeconds(10);
    private static final Evaluation PASSING = new Evaluation(true, BigDecimal.ONE, List.of());

    private record EventRow(String kind, Integer attempt, String workerId, String message) {
    }

    @Autowired
    private RestTestClient restTestClient;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private RunRepository runRepository;

    @Autowired
    private RunService runService;

    @Autowired
    private LeaseProperties leaseProperties;

    @BeforeEach
    void truncateRuns() {
        jdbcClient.sql("TRUNCATE TABLE run_events, runs").update();
    }

    @Test
    void cancelQueuedRunWritesCancelledEventWithoutWorker() {
        var runId = queuedRun();

        restTestClient.post()
                .uri(CANCEL_URI, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("cancelled")
                .jsonPath("$.attempt").isEqualTo(0)
                .jsonPath("$.workerId").isEmpty()
                .jsonPath("$.leaseExpiresAt").isEmpty()
                .jsonPath("$.finishedAt").exists();

        restTestClient.get()
                .uri(RUN_URI, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.events.length()").isEqualTo(1)
                .jsonPath("$.events[0].kind").isEqualTo("cancelled")
                .jsonPath("$.events[0].message").isEqualTo(CLIENT_NAME)
                .jsonPath("$.events[0].attempt").isEmpty()
                .jsonPath("$.events[0].workerId").isEmpty();
    }

    @Test
    void cancelRequeuedRunWritesCancelledEventWithoutAttempt() {
        var runId = queuedRun();
        claim();
        lapseLease(runId);
        runRepository.sweepExpiredLeases(leaseProperties.maxAttempts());
        assertThat(statusOf(runId)).isEqualTo("QUEUED");

        runService.cancel(runId, CLIENT_NAME);

        assertThat(eventsOf(runId).getLast())
                .isEqualTo(new EventRow("CANCELLED", null, null, CLIENT_NAME));
    }

    @Test
    void cancelRunningRunRecordsHolderAndAttempt() {
        var runId = queuedRun();
        claim();

        restTestClient.post()
                .uri(CANCEL_URI, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("cancelled")
                .jsonPath("$.workerId").isEqualTo(WORKER_ID)
                .jsonPath("$.leaseExpiresAt").isEmpty();

        assertThat(eventsOf(runId).getLast())
                .isEqualTo(new EventRow("CANCELLED", FIRST_ATTEMPT, WORKER_ID, CLIENT_NAME));
    }

    @Test
    void cancelUnknownRunReturnsNotFound() {
        restTestClient.post()
                .uri(CANCEL_URI, UUID.randomUUID())
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.type").isEqualTo("urn:agent-runner:problem:run-not-found");
    }

    @Test
    void workerKeyCannotCancel() {
        var runId = queuedRun();

        restTestClient.post()
                .uri(CANCEL_URI, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .exchange()
                .expectStatus().isForbidden()
                .expectBody()
                .jsonPath("$.type").isEqualTo("urn:agent-runner:problem:forbidden");
        assertThat(statusOf(runId)).isEqualTo("QUEUED");
    }

    @Test
    void cancellingAHeldRunReturnsConflict() {
        var runId = queuedRun();
        claim();
        completeViaHttp(runId, new EvaluationRequest(false, 0.2, List.of()))
                .jsonPath("$.status").isEqualTo("awaiting_approval");

        cancelExpectingConflict(runId);

        assertThat(statusOf(runId)).isEqualTo("AWAITING_APPROVAL");
        assertThat(cancelledEventCount(runId)).isZero();
    }

    @ParameterizedTest
    @EnumSource(value = RunStatus.class, names = { "SUCCEEDED", "FAILED", "CANCELLED" })
    void cancellingAFinishedRunReturnsConflict(final RunStatus finished) {
        var runId = queuedRun();
        switch (finished) {
            case SUCCEEDED -> {
                claim();
                completeViaHttp(runId, new EvaluationRequest(true, 1.0, List.of()));
            }
            case FAILED -> {
                claim();
                restTestClient.post()
                        .uri(WORKER_RUN_URI + "/completion", WORKER_ID, runId)
                        .header(HttpHeaders.AUTHORIZATION,
                                TestApiKeys.workerAuthorization(WORKER_ID))
                        .body(new RunCompletionRequest(FIRST_ATTEMPT, CompletionStatus.FAILED))
                        .exchange()
                        .expectStatus().isOk();
            }
            default -> runService.cancel(runId, CLIENT_NAME);
        }
        var cancelledEventsBefore = cancelledEventCount(runId);

        cancelExpectingConflict(runId);

        assertThat(statusOf(runId)).isEqualTo(finished.name());
        assertThat(cancelledEventCount(runId)).isEqualTo(cancelledEventsBefore);
    }

    @Test
    void workerWritesAfterCancelReturnConflict() {
        var runId = queuedRun();
        claim();
        runService.cancel(runId, CLIENT_NAME);
        var eventsBefore = eventsOf(runId);

        restTestClient.post()
                .uri(WORKER_RUN_URI + "/heartbeat", WORKER_ID, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new HeartbeatRequest(FIRST_ATTEMPT))
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.CONFLICT)
                .expectBody()
                .jsonPath("$.type").isEqualTo(NOT_HELD_TYPE);
        restTestClient.post()
                .uri(WORKER_RUN_URI + "/events", WORKER_ID, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new RunEventRequest(FIRST_ATTEMPT, RunStage.PLAN, null))
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.CONFLICT)
                .expectBody()
                .jsonPath("$.type").isEqualTo(NOT_HELD_TYPE);
        restTestClient.post()
                .uri(WORKER_RUN_URI + "/completion", WORKER_ID, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new RunCompletionRequest(FIRST_ATTEMPT, CompletionStatus.SUCCEEDED,
                        new EvaluationRequest(true, 1.0, List.of())))
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.CONFLICT)
                .expectBody()
                .jsonPath("$.type").isEqualTo(NOT_HELD_TYPE);

        restTestClient.get()
                .uri(RUN_URI, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("cancelled")
                .jsonPath("$.events[-1:].kind").isEqualTo("cancelled");
        assertThat(eventsOf(runId)).isEqualTo(eventsBefore);
    }

    @Test
    void theDatabaseRefusesACancelledRunWithALease() {
        var runId = queuedRun();
        claim();

        assertThatThrownBy(() -> jdbcClient
                .sql("UPDATE runs SET status = 'CANCELLED', finished_at = now() WHERE id = :id")
                .param("id", runId)
                .update())
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("cancelled_has_no_lease");
    }

    @Test
    void theDatabaseRefusesACancelledRunWithoutFinishedAt() {
        var runId = queuedRun();

        assertThatThrownBy(() -> jdbcClient
                .sql("UPDATE runs SET status = 'CANCELLED' WHERE id = :id")
                .param("id", runId)
                .update())
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("terminal_has_finished_at");
    }

    @Test
    void cancelRacingClaimEndsCancelledWithOneEvent() throws Exception {
        for (var round = 0; round < RACE_ROUNDS; round++) {
            jdbcClient.sql("TRUNCATE TABLE run_events, runs").update();
            var runId = queuedRun();

            var claimed = race(
                    () -> runRepository.claimNext(WORKER_ID, LEASE_MILLIS).isPresent(),
                    () -> {
                        runService.cancel(runId, CLIENT_NAME);
                        return true;
                    });

            assertThat(statusOf(runId)).as("round %d", round).isEqualTo("CANCELLED");
            var events = eventsOf(runId);
            assertThat(events).as("round %d", round).hasSize(1);
            var expected = claimed.getFirst()
                    ? new EventRow("CANCELLED", FIRST_ATTEMPT, WORKER_ID, CLIENT_NAME)
                    : new EventRow("CANCELLED", null, null, CLIENT_NAME);
            assertThat(events.getFirst()).as("round %d", round).isEqualTo(expected);
        }
    }

    @Test
    void cancelRacingCompletionHasOneWinner() throws Exception {
        for (var round = 0; round < RACE_ROUNDS; round++) {
            jdbcClient.sql("TRUNCATE TABLE run_events, runs").update();
            var runId = queuedRun();
            claim();

            var outcomes = race(
                    () -> attempt(() -> runService.complete(runId, WORKER_ID, FIRST_ATTEMPT,
                            CompletionStatus.SUCCEEDED, "done", null, PASSING)),
                    () -> attempt(() -> runService.cancel(runId, CLIENT_NAME)));

            assertThat(outcomes.stream().filter((failure) -> failure != null))
                    .as("round %d", round)
                    .hasSize(1)
                    .allSatisfy((failure) -> assertThat(failure)
                            .isInstanceOfAny(RunNotHeldException.class,
                                    RunNotCancellableException.class));
            var cancelWon = outcomes.get(0) != null;
            assertThat(statusOf(runId)).as("round %d", round)
                    .isEqualTo(cancelWon ? "CANCELLED" : "SUCCEEDED");
            assertThat(eventsOf(runId).stream()
                    .filter((event) -> event.kind().equals("COMPLETED")
                            || event.kind().equals("CANCELLED")))
                    .as("round %d", round).hasSize(1);
        }
    }

    @Test
    void secondConcurrentCancelReturnsConflict() throws Exception {
        var runId = queuedRun();
        claim();
        var startingGun = new CountDownLatch(1);

        try (var executor = Executors.newFixedThreadPool(CONCURRENT_CANCELS)) {
            var futures = IntStream.range(0, CONCURRENT_CANCELS)
                    .<Callable<Throwable>>mapToObj((i) -> () -> {
                        startingGun.await();
                        return attempt(() -> runService.cancel(runId, CLIENT_NAME));
                    })
                    .map(executor::submit)
                    .toList();
            startingGun.countDown();

            var failures = futures.stream().map(RunCancelIT::await).toList();

            assertThat(failures.stream().filter((failure) -> failure == null)).hasSize(1);
            assertThat(failures.stream().filter((failure) -> failure != null))
                    .hasSize(CONCURRENT_CANCELS - 1)
                    .allSatisfy((failure) -> assertThat(failure)
                            .isInstanceOf(RunNotCancellableException.class));
            assertThat(cancelledEventCount(runId)).isEqualTo(1);
        }
    }

    @Test
    void cancelRacingLeaseSweepEndsCancelled() throws Exception {
        for (var round = 0; round < RACE_ROUNDS; round++) {
            jdbcClient.sql("TRUNCATE TABLE run_events, runs").update();
            var runId = queuedRun();
            claim();
            lapseLease(runId);

            race(() -> runRepository.sweepExpiredLeases(leaseProperties.maxAttempts()),
                    () -> runService.cancel(runId, CLIENT_NAME));

            assertThat(statusOf(runId)).as("round %d", round).isEqualTo("CANCELLED");
            var swept = new EventRow("LEASE_EXPIRED", FIRST_ATTEMPT, WORKER_ID, null);
            var cancelledByClient = new EventRow("CANCELLED", FIRST_ATTEMPT, WORKER_ID,
                    CLIENT_NAME);
            var cancelledAfterSweep = new EventRow("CANCELLED", null, null, CLIENT_NAME);
            var events = eventsOf(runId).stream()
                    .map((event) -> event.kind().equals("LEASE_EXPIRED")
                            ? new EventRow(event.kind(), event.attempt(), event.workerId(), null)
                            : event)
                    .toList();
            assertThat(events).as("round %d", round).isIn(
                    List.of(swept, cancelledAfterSweep), List.of(cancelledByClient));
        }
    }

    private UUID queuedRun() {
        return runRepository.createRun("do the thing", RunPriority.NORMAL, List.of()).id();
    }

    private void claim() {
        assertThat(runRepository.claimNext(WORKER_ID, LEASE_MILLIS)).isPresent();
    }

    private void lapseLease(final UUID runId) {
        jdbcClient.sql("UPDATE runs SET lease_expires_at = now() - interval '1 second' "
                + "WHERE id = :id")
                .param("id", runId)
                .update();
    }

    private RestTestClient.BodyContentSpec completeViaHttp(final UUID runId,
            final EvaluationRequest evaluation) {
        return restTestClient.post()
                .uri(WORKER_RUN_URI + "/completion", WORKER_ID, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(new RunCompletionRequest(FIRST_ATTEMPT, CompletionStatus.SUCCEEDED,
                        evaluation))
                .exchange()
                .expectStatus().isOk()
                .expectBody();
    }

    private void cancelExpectingConflict(final UUID runId) {
        restTestClient.post()
                .uri(CANCEL_URI, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.CONFLICT)
                .expectBody()
                .jsonPath("$.type").isEqualTo(NOT_CANCELLABLE_TYPE);
    }

    private String statusOf(final UUID runId) {
        return jdbcClient.sql("SELECT status::text FROM runs WHERE id = :id")
                .param("id", runId)
                .query(String.class)
                .single();
    }

    private List<EventRow> eventsOf(final UUID runId) {
        return jdbcClient.sql("SELECT kind::text AS kind, attempt, worker_id, message "
                + "FROM run_events WHERE run_id = :id ORDER BY id")
                .param("id", runId)
                .query(EventRow.class)
                .list();
    }

    private long cancelledEventCount(final UUID runId) {
        return eventsOf(runId).stream().filter((event) -> event.kind().equals("CANCELLED"))
                .count();
    }

    private static Throwable attempt(final Runnable action) {
        try {
            action.run();
            return null;
        } catch (RuntimeException e) {
            return e;
        }
    }

    // Two actions behind one start latch; results come back in argument order.
    @SafeVarargs
    private static <T> List<T> race(final Callable<T>... actions) throws Exception {
        var startingGun = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(actions.length)) {
            var futures = new ArrayList<Future<T>>();
            for (var action : actions) {
                futures.add(executor.submit(() -> {
                    startingGun.await();
                    return action.call();
                }));
            }
            startingGun.countDown();

            return futures.stream().map(RunCancelIT::await).toList();
        }
    }

    private static <T> T await(final Future<T> future) {
        try {
            return future.get(TASK_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException | ExecutionException | TimeoutException e) {
            throw new IllegalStateException("Race task failed", e);
        }
    }
}
