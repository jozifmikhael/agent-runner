package dev.agentrunner.controlplane.run.listener;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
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
import dev.agentrunner.controlplane.run.entity.RunPriority;
import dev.agentrunner.controlplane.run.repository.RunRepository;
import dev.agentrunner.controlplane.run.service.ClaimSignal;
import dev.agentrunner.controlplane.run.service.RunService;
import dev.agentrunner.controlplane.support.PostgresContainerConfig;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(PostgresContainerConfig.class)
class RunNotificationListenerIT {

    private static final String WORKER_ID = "worker-1";
    private static final Duration LONG_WAIT = Duration.ofSeconds(5);
    private static final Duration WAKE_BOUND = Duration.ofSeconds(2);
    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(10);

    @Autowired
    private RunNotificationListener runNotificationListener;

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
    void aWaitingClaimIsWokenByNotificationsAfterTheListenerConnectionIsKilledAndRestored()
            throws Exception {
        awaitListenerListening(Set.of());
        var killedBackendPids = terminateListenerConnections();
        awaitListenerListening(killedBackendPids);
        var waitingClaim = CompletableFuture.supplyAsync(
                () -> runService.claimNext(WORKER_ID, LONG_WAIT));
        awaitParkedClaims(1);

        var submittedAt = System.nanoTime();
        var created = runRepository.createRun("do the thing", RunPriority.NORMAL, List.of());
        Optional<Run> claimed = waitingClaim.get(TEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        var elapsed = Duration.ofNanos(System.nanoTime() - submittedAt);

        assertThat(claimed)
                .hasValueSatisfying((run) -> assertThat(run.id()).isEqualTo(created.id()));
        assertThat(elapsed).isLessThan(WAKE_BOUND);
    }

    @Test
    void reconnectingWakesWaitersEvenWhenNoNotificationWasSent() {
        awaitListenerListening(Set.of());
        var generationBefore = claimSignal.currentGeneration();
        var killedBackendPids = terminateListenerConnections();

        awaitListenerListening(killedBackendPids);

        Awaitility.await()
                .atMost(TEST_TIMEOUT)
                .until(() -> claimSignal.currentGeneration() > generationBefore);
    }

    // The application name is unique to this context's listener, so this never touches the
    // listeners of other cached contexts sharing the container.
    // A listener backend's last statement stays visible in pg_stat_activity once it is idle, and
    // the channels are subscribed in order, so the last one showing there means every
    // subscription is in place, not just the connection.
    private void awaitListenerListening(final Set<Integer> excludedBackendPids) {
        Awaitility.await()
                .atMost(TEST_TIMEOUT)
                .until(() -> listeningBackendPids().stream()
                        .anyMatch((pid) -> !excludedBackendPids.contains(pid)));
    }

    private Set<Integer> listeningBackendPids() {
        return new HashSet<>(jdbcClient.sql("SELECT pid FROM pg_stat_activity "
                + "WHERE application_name = :name AND query = :lastListenStatement")
                .param("name", runNotificationListener.applicationName())
                .param("lastListenStatement",
                        "LISTEN " + RunNotificationListener.CHANNELS.getLast())
                .query(Integer.class)
                .list());
    }

    private Set<Integer> terminateListenerConnections() {
        var pids = listeningBackendPids();
        pids.forEach((pid) -> jdbcClient.sql("SELECT pg_terminate_backend(:pid)")
                .param("pid", pid)
                .query(Boolean.class)
                .single());

        return pids;
    }

    private void awaitParkedClaims(final int expected) {
        Awaitility.await()
                .atMost(TEST_TIMEOUT)
                .until(() -> claimSignal.waiterCount() == expected);
    }
}
