package dev.agentrunner.controlplane.run.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import dev.agentrunner.controlplane.run.config.LeaseProperties;
import dev.agentrunner.controlplane.run.entity.LeaseSweepResult;
import dev.agentrunner.controlplane.run.entity.Run;
import dev.agentrunner.controlplane.run.entity.RunEventKind;
import dev.agentrunner.controlplane.run.entity.RunPriority;
import dev.agentrunner.controlplane.run.entity.RunStatus;
import dev.agentrunner.controlplane.run.repository.RunRepository;
import dev.agentrunner.controlplane.support.PostgresContainerConfig;

// Calls sweepExpiredLeases() directly rather than waiting on @Scheduled: the integrationTest
// classpath's application.yaml sets the sweep interval to 1h so it never fires mid-test anyway.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(PostgresContainerConfig.class)
class LeaseExpiryIT {

    private static final String WORKER_ID = "worker-1";
    private static final int SWEEP_RACE_ROUNDS = 50;
    private static final int SWEEP_RACE_RUNS = 10;

    @Autowired
    private RunRepository runRepository;

    @Autowired
    private LeaseSweepService leaseSweepService;

    @Autowired
    private LeaseProperties leaseProperties;

    @Autowired
    private JdbcClient jdbcClient;

    @BeforeEach
    void truncateRuns() {
        jdbcClient.sql("TRUNCATE TABLE run_events, runs").update();
    }

    @Test
    void lapsedLeaseBelowMaxAttemptsIsRequeuedWithLeaseExpiredEvent() {
        var run = runRepository.createRun("do the thing", RunPriority.NORMAL, List.of());
        var claimed = claimTheOnlyQueuedRun();
        setStage(run.id(), "PLAN");
        lapseLeaseFor(run.id());

        leaseSweepService.sweepExpiredLeases();

        var reloaded = runRepository.findById(run.id()).orElseThrow();
        assertThat(reloaded.status()).isEqualTo(RunStatus.QUEUED);
        assertThat(reloaded.workerId()).isNull();
        assertThat(reloaded.claimedAt()).isNull();
        assertThat(reloaded.leaseExpiresAt()).isNull();
        assertThat(reloaded.stage()).isNull();
        assertThat(reloaded.attempt()).isEqualTo(claimed.attempt());
        assertThat(eventKindsFor(run.id())).containsExactly(RunEventKind.LEASE_EXPIRED);
    }

    @Test
    void lapsedLeaseAtMaxAttemptsFailsWithFinishedAt() {
        var run = runRepository.createRun("do the thing", RunPriority.NORMAL, List.of());
        claimTheOnlyQueuedRun();
        setAttempt(run.id(), leaseProperties.maxAttempts());
        lapseLeaseFor(run.id());

        leaseSweepService.sweepExpiredLeases();

        var reloaded = runRepository.findById(run.id()).orElseThrow();
        assertThat(reloaded.status()).isEqualTo(RunStatus.FAILED);
        assertThat(reloaded.finishedAt()).isNotNull();
        assertThat(eventKindsFor(run.id())).containsExactly(RunEventKind.LEASE_EXPIRED);
    }

    @Test
    void liveLeaseIsUntouchedBySweep() {
        var run = runRepository.createRun("do the thing", RunPriority.NORMAL, List.of());
        var claimed = claimTheOnlyQueuedRun();

        leaseSweepService.sweepExpiredLeases();

        var reloaded = runRepository.findById(run.id()).orElseThrow();
        assertThat(reloaded.status()).isEqualTo(RunStatus.RUNNING);
        assertThat(reloaded.leaseExpiresAt()).isEqualTo(claimed.leaseExpiresAt());
        assertThat(eventKindsFor(run.id())).isEmpty();
    }

    @Test
    void concurrentSweepsWriteOneAttributedLeaseExpiredPerRun() throws Exception {
        for (var round = 0; round < SWEEP_RACE_ROUNDS; round++) {
            jdbcClient.sql("TRUNCATE TABLE run_events, runs").update();
            jdbcClient.sql("""
                    INSERT INTO runs (task, status, attempt, worker_id, claimed_at,
                        lease_expires_at)
                    SELECT 'sweep-race', 'RUNNING', 1, :workerId, now(),
                        now() - interval '1 second'
                    FROM generate_series(1, :runs)
                    """)
                    .param("workerId", WORKER_ID)
                    .param("runs", SWEEP_RACE_RUNS)
                    .update();
            var startingGun = new CountDownLatch(1);

            List<LeaseSweepResult> swept = new ArrayList<>();
            try (var executor = Executors.newFixedThreadPool(2)) {
                var futures = List.of(
                        executor.submit(sweepAfter(startingGun)),
                        executor.submit(sweepAfter(startingGun)));
                startingGun.countDown();
                for (var future : futures) {
                    swept.addAll(future.get());
                }
            }

            var sweptIds = swept.stream().map(LeaseSweepResult::id).toList();
            assertThat(sweptIds).as("round %d: each run swept once", round)
                    .hasSize(SWEEP_RACE_RUNS)
                    .doesNotHaveDuplicates();
            var events = jdbcClient.sql("""
                    SELECT kind::text || ',' || attempt || ',' || worker_id
                    FROM run_events
                    """)
                    .query(String.class)
                    .list();
            assertThat(events).as("round %d: one attributed event per run", round)
                    .hasSize(SWEEP_RACE_RUNS)
                    .allMatch("LEASE_EXPIRED,1,worker-1"::equals);
        }
    }

    private Callable<List<LeaseSweepResult>> sweepAfter(final CountDownLatch startingGun) {
        return () -> {
            startingGun.await();
            return runRepository.sweepExpiredLeases(leaseProperties.maxAttempts());
        };
    }

    private Run claimTheOnlyQueuedRun() {
        return runRepository.claimNext(WORKER_ID, leaseProperties.duration().toMillis())
                .orElseThrow();
    }

    private void lapseLeaseFor(final UUID runId) {
        jdbcClient.sql("UPDATE runs SET lease_expires_at = now() - interval '1 second' "
                + "WHERE id = :id")
                .param("id", runId)
                .update();
    }

    private void setAttempt(final UUID runId, final int attempt) {
        jdbcClient.sql("UPDATE runs SET attempt = :attempt WHERE id = :id")
                .param("attempt", attempt)
                .param("id", runId)
                .update();
    }

    private void setStage(final UUID runId, final String stage) {
        jdbcClient.sql("UPDATE runs SET stage = :stage WHERE id = :id")
                .param("stage", stage)
                .param("id", runId)
                .update();
    }

    private List<RunEventKind> eventKindsFor(final UUID runId) {
        return jdbcClient.sql("SELECT kind::text AS kind FROM run_events WHERE run_id = :id")
                .param("id", runId)
                .query(String.class)
                .list()
                .stream()
                .map(RunEventKind::valueOf)
                .toList();
    }
}
