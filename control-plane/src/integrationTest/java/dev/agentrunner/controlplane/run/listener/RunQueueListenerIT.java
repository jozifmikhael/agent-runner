package dev.agentrunner.controlplane.run.listener;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import dev.agentrunner.controlplane.run.entity.Run;
import dev.agentrunner.controlplane.run.repository.RunRepository;
import dev.agentrunner.controlplane.run.service.ClaimSignal;
import dev.agentrunner.controlplane.run.service.RunService;
import dev.agentrunner.controlplane.support.PostgresContainerConfig;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(PostgresContainerConfig.class)
class RunQueueListenerIT {

    private static final String WORKER_ID = "worker-1";
    private static final Duration LONG_WAIT = Duration.ofSeconds(5);
    private static final Duration WAKE_BOUND = Duration.ofSeconds(2);
    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(10);

    @Autowired
    private RunService runService;

    @Autowired
    private RunRepository runRepository;

    @Autowired
    private ClaimSignal claimSignal;

    @Autowired
    private JdbcClient jdbcClient;

    @BeforeEach
    void truncateRuns() {
        jdbcClient.sql("TRUNCATE TABLE run_events, runs").update();
    }

    @Test
    void aWaitingClaimIsStillWokenAfterTheListenerConnectionIsKilled() throws Exception {
        awaitListenerConnected();
        terminateListenerConnections();
        var waitingClaim = CompletableFuture.supplyAsync(
                () -> runService.claimNext(WORKER_ID, LONG_WAIT));
        awaitParkedClaims(1);

        var submittedAt = System.nanoTime();
        var created = runRepository.createRun("do the thing");
        Optional<Run> claimed = waitingClaim.get(TEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        var elapsed = Duration.ofNanos(System.nanoTime() - submittedAt);

        assertThat(claimed).hasValueSatisfying((run) -> assertThat(run.id()).isEqualTo(created.id()));
        assertThat(elapsed).isLessThan(WAKE_BOUND);
    }

    private void awaitListenerConnected() {
        Awaitility.await()
                .atMost(TEST_TIMEOUT)
                .until(() -> listenerConnectionCount() > 0);
    }

    private long listenerConnectionCount() {
        return jdbcClient.sql("SELECT count(*) FROM pg_stat_activity "
                + "WHERE application_name = :name")
                .param("name", "agent-runner-queue-listener")
                .query(Long.class)
                .single();
    }

    private void terminateListenerConnections() {
        jdbcClient.sql("SELECT pg_terminate_backend(pid) FROM pg_stat_activity "
                + "WHERE application_name = :name")
                .param("name", "agent-runner-queue-listener")
                .query(Boolean.class)
                .list();
    }

    private void awaitParkedClaims(final int expected) {
        Awaitility.await()
                .atMost(TEST_TIMEOUT)
                .until(() -> claimSignal.waiterCount() == expected);
    }
}
