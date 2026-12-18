package dev.agentrunner.controlplane.run;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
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

import dev.agentrunner.controlplane.run.config.LeaseProperties;
import dev.agentrunner.controlplane.run.dto.RunRequest;
import dev.agentrunner.controlplane.run.dto.RunResponse;
import dev.agentrunner.controlplane.run.entity.RunPriority;
import dev.agentrunner.controlplane.run.repository.RunRepository;
import dev.agentrunner.controlplane.run.service.ClaimSignal;
import dev.agentrunner.controlplane.run.service.LeaseSweepService;
import dev.agentrunner.controlplane.support.PostgresContainerConfig;
import dev.agentrunner.controlplane.support.TestApiKeys;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@Import(PostgresContainerConfig.class)
class LongPollClaimIT {

    private static final String WORKER_ID = "worker-1";
    private static final String OTHER_WORKER_ID = "worker-2";
    private static final int LONG_WAIT_SECONDS = 5;
    private static final Duration WAKE_BOUND = Duration.ofSeconds(2);
    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(10);

    @Autowired
    private RestTestClient restTestClient;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private RunRepository runRepository;

    @Autowired
    private LeaseSweepService leaseSweepService;

    @Autowired
    private LeaseProperties leaseProperties;

    @Autowired
    private ClaimSignal claimSignal;

    @BeforeEach
    void truncateRuns() {
        jdbcClient.sql("TRUNCATE TABLE run_events, runs").update();
    }

    @Test
    void aWaitingClaimIsWokenByASubmitWellBeforeItsDeadline() throws Exception {
        var waitingClaim = startClaim(WORKER_ID, LONG_WAIT_SECONDS);
        awaitParkedClaims(1);

        var submittedAt = System.nanoTime();
        var created = submit("do the thing");
        var outcome = waitingClaim.get(TEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS);

        assertThat(outcome.status()).isEqualTo(HttpStatus.OK);
        assertThat(outcome.run().id()).isEqualTo(created.id());
        assertThat(Duration.ofNanos(outcome.finishedAtNanos() - submittedAt))
                .isLessThan(WAKE_BOUND);
    }

    @Test
    void anEmptyLongPollReturnsNoContentWithoutRetryAfterOnceTheWaitHasElapsed()
            throws Exception {
        var outcome = startClaim(WORKER_ID, 1).get(TEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS);

        assertThat(outcome.status()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(outcome.retryAfter()).isNull();
        assertThat(outcome.elapsed()).isGreaterThanOrEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void anEmptyShortPollReturnsNoContentWithRetryAfterAtOnce() throws Exception {
        var outcome = startClaim(WORKER_ID, 0).get(TEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS);

        assertThat(outcome.status()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(outcome.retryAfter()).isEqualTo("2");
        assertThat(outcome.elapsed()).isLessThan(WAKE_BOUND);
    }

    @Test
    void aLeaseExpiryRequeueWakesAWaitingClaimWithANewAttempt() throws Exception {
        var run = runRepository.createRun("do the thing", RunPriority.NORMAL, List.of());
        runRepository.claimNext(WORKER_ID, leaseProperties.duration().toMillis()).orElseThrow();
        lapseLeaseFor(run.id());
        var waitingClaim = startClaim(OTHER_WORKER_ID, LONG_WAIT_SECONDS);
        awaitParkedClaims(1);

        var sweptAt = System.nanoTime();
        leaseSweepService.sweepExpiredLeases();
        var outcome = waitingClaim.get(TEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS);

        assertThat(outcome.status()).isEqualTo(HttpStatus.OK);
        assertThat(outcome.run().id()).isEqualTo(run.id());
        assertThat(outcome.run().attempt()).isEqualTo(2);
        assertThat(Duration.ofNanos(outcome.finishedAtNanos() - sweptAt)).isLessThan(WAKE_BOUND);
    }

    private CompletableFuture<ClaimOutcome> startClaim(final String workerId,
            final int waitSeconds) {
        return CompletableFuture.supplyAsync(() -> {
            var startedAt = System.nanoTime();
            var result = restTestClient.post()
                    .uri("/api/v1/workers/{workerId}/claims?waitSeconds={waitSeconds}", workerId,
                            waitSeconds)
                    .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(workerId))
                    .exchange()
                    .returnResult(RunResponse.class);
            var finishedAt = System.nanoTime();

            return new ClaimOutcome(HttpStatus.valueOf(result.getStatus().value()),
                    result.getResponseHeaders().getFirst("Retry-After"),
                    result.getResponseBody(), startedAt, finishedAt);
        });
    }

    private void awaitParkedClaims(final int expected) {
        Awaitility.await()
                .atMost(TEST_TIMEOUT)
                .until(() -> claimSignal.waiterCount() == expected);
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

    private void lapseLeaseFor(final UUID runId) {
        jdbcClient.sql("UPDATE runs SET lease_expires_at = now() - interval '1 second' "
                + "WHERE id = :id")
                .param("id", runId)
                .update();
    }

    private record ClaimOutcome(HttpStatus status, String retryAfter, RunResponse run,
            long startedAtNanos, long finishedAtNanos) {

        Duration elapsed() {
            return Duration.ofNanos(finishedAtNanos - startedAtNanos);
        }
    }
}
