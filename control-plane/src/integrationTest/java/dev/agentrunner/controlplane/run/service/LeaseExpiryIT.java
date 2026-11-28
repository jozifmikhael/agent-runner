package dev.agentrunner.controlplane.run.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import dev.agentrunner.controlplane.run.config.LeaseProperties;
import dev.agentrunner.controlplane.run.entity.Run;
import dev.agentrunner.controlplane.run.entity.RunEventKind;
import dev.agentrunner.controlplane.run.entity.RunStatus;
import dev.agentrunner.controlplane.run.repository.RunRepository;
import dev.agentrunner.controlplane.support.PostgresContainerConfig;

// Calls sweepExpiredLeases() directly rather than waiting on @Scheduled: the integrationTest
// classpath's application.yaml sets the sweep interval to 1h so it never fires mid-test anyway.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(PostgresContainerConfig.class)
class LeaseExpiryIT {

    private static final String WORKER_ID = "worker-1";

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
        var run = runRepository.createRun("do the thing");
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
        var run = runRepository.createRun("do the thing");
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
        var run = runRepository.createRun("do the thing");
        var claimed = claimTheOnlyQueuedRun();

        leaseSweepService.sweepExpiredLeases();

        var reloaded = runRepository.findById(run.id()).orElseThrow();
        assertThat(reloaded.status()).isEqualTo(RunStatus.RUNNING);
        assertThat(reloaded.leaseExpiresAt()).isEqualTo(claimed.leaseExpiresAt());
        assertThat(eventKindsFor(run.id())).isEmpty();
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
