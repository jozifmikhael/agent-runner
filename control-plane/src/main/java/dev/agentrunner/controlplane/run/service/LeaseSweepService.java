package dev.agentrunner.controlplane.run.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import dev.agentrunner.controlplane.run.entity.RunStatus;
import dev.agentrunner.controlplane.run.repository.RunRepository;

@Service
public class LeaseSweepService {

    private static final Logger log = LoggerFactory.getLogger(LeaseSweepService.class);

    private final RunRepository runRepository;

    public LeaseSweepService(final RunRepository runRepository) {
        this.runRepository = runRepository;
    }

    // Also called directly by LeaseExpiryIT, which configures a sweep-interval far longer than
    // any test run so this scheduled trigger never fires mid-test.
    @Scheduled(fixedDelayString = "${agent-runner.lease.sweep-interval}")
    public void sweepExpiredLeases() {
        var outcomes = runRepository.sweepExpiredLeases();
        if (outcomes.isEmpty()) {
            return;
        }

        var requeuedCount = outcomes.stream()
                .filter((outcome) -> outcome.status() == RunStatus.QUEUED)
                .count();
        var failedCount = outcomes.size() - requeuedCount;
        log.info("Lease sweep requeued {} run(s) and failed {} run(s)", requeuedCount,
                failedCount);
        outcomes.forEach((outcome) -> log.debug("Lease expired for run {}, now {}",
                outcome.id(), outcome.status()));
    }
}
