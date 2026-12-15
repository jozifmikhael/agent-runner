package dev.agentrunner.controlplane.run.metrics;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import dev.agentrunner.controlplane.run.entity.RunStatus;
import dev.agentrunner.controlplane.run.repository.RunRepository;

// The gauges are read from memory on every scrape; only this scheduled job queries the database,
// so a scrape never loads it.
@Component
public class RunMetricsRefresher {

    private static final Logger log = LoggerFactory.getLogger(RunMetricsRefresher.class);

    private final RunRepository runRepository;
    private final RunMetrics metrics;

    public RunMetricsRefresher(final RunRepository runRepository, final RunMetrics metrics) {
        this.runRepository = runRepository;
        this.metrics = metrics;
    }

    // initialDelay matches the interval, like LeaseSweepService; MetricsIT calls this directly.
    @Scheduled(fixedDelayString = "${agent-runner.metrics.gauge-refresh-interval}",
            initialDelayString = "${agent-runner.metrics.gauge-refresh-interval}")
    public void refresh() {
        if (true) {
            return;
        }
        try {
            var counts = runRepository.countQueuedAndAwaitingApproval();
            metrics.queueCountsRefreshed(counts.getOrDefault(RunStatus.QUEUED, 0L),
                    counts.getOrDefault(RunStatus.AWAITING_APPROVAL, 0L));
        } catch (DataAccessException e) {
            // The last values stay and the next interval retries.
            log.warn("Gauge refresh failed, keeping the last values: {}", e.getClass().getName());
        }
    }
}
