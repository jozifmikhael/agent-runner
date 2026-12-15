package dev.agentrunner.controlplane.run.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import dev.agentrunner.controlplane.run.config.LeaseProperties;
import dev.agentrunner.controlplane.run.entity.LeaseSweepResult;
import dev.agentrunner.controlplane.run.entity.RunStatus;
import dev.agentrunner.controlplane.run.metrics.RunMetrics;
import dev.agentrunner.controlplane.run.repository.RunRepository;

@Service
public class LeaseSweepService {

    private static final Logger log = LoggerFactory.getLogger(LeaseSweepService.class);

    private final RunRepository runRepository;
    private final LeaseProperties leaseProperties;
    private final RunMetrics metrics;

    public LeaseSweepService(final RunRepository runRepository,
            final LeaseProperties leaseProperties, final RunMetrics metrics) {
        this.runRepository = runRepository;
        this.leaseProperties = leaseProperties;
        this.metrics = metrics;
    }

    // initialDelay matches the interval so this never fires at context start, only after one
    // full interval has passed; also called directly by LeaseExpiryIT, which configures a
    // sweep-interval far longer than any test run so this scheduled trigger never fires mid-test
    // either way.
    @Scheduled(fixedDelayString = "${agent-runner.lease.sweep-interval}",
            initialDelayString = "${agent-runner.lease.sweep-interval}")
    public void sweepExpiredLeases() {
        var outcomes = runRepository.sweepExpiredLeases(leaseProperties.maxAttempts());
        if (outcomes.isEmpty()) {
            return;
        }

        outcomes.forEach(this::recordMetrics);

        var requeuedCount = outcomes.stream()
                .filter((outcome) -> outcome.status() == RunStatus.QUEUED)
                .count();
        var failedCount = outcomes.size() - requeuedCount;
        log.info("Lease sweep requeued {} run(s) and failed {} run(s)", requeuedCount,
                failedCount);
        outcomes.forEach((outcome) -> log.debug("Lease expired for run {}, now {}",
                outcome.id(), outcome.status()));
    }

    // A run the sweep fails is a finished run; a requeued one is still in flight.
    private void recordMetrics(final LeaseSweepResult outcome) {
        metrics.leaseExpired(outcome.status());
        if (outcome.status() == RunStatus.FAILED) {
            metrics.runFinished(RunStatus.FAILED, outcome.id().toString());
        }
    }
}
