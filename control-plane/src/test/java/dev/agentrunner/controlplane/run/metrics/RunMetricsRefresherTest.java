package dev.agentrunner.controlplane.run.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import dev.agentrunner.controlplane.run.entity.RunStatus;
import dev.agentrunner.controlplane.run.repository.RunRepository;

@ExtendWith(MockitoExtension.class)
class RunMetricsRefresherTest {

    @Mock
    private RunRepository runRepository;

    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

    private RunMetricsRefresher refresher() {
        return new RunMetricsRefresher(runRepository, new RunMetrics(meterRegistry));
    }

    @Test
    void gaugesAreNaNBeforeFirstRefresh() {
        refresher();

        assertThat(gauge("agent_runner.queue.depth")).isNaN();
        assertThat(gauge("agent_runner.runs.awaiting_approval")).isNaN();
    }

    @Test
    void refreshSetsBothGauges() {
        when(runRepository.countQueuedAndAwaitingApproval())
                .thenReturn(Map.of(RunStatus.QUEUED, 4L, RunStatus.AWAITING_APPROVAL, 2L));

        refresher().refresh();

        assertThat(gauge("agent_runner.queue.depth")).isEqualTo(4.0);
        assertThat(gauge("agent_runner.runs.awaiting_approval")).isEqualTo(2.0);
    }

    @Test
    void missingStatusIsZero() {
        when(runRepository.countQueuedAndAwaitingApproval())
                .thenReturn(Map.of(RunStatus.QUEUED, 4L));

        refresher().refresh();

        assertThat(gauge("agent_runner.queue.depth")).isEqualTo(4.0);
        assertThat(gauge("agent_runner.runs.awaiting_approval")).isZero();
    }

    @Test
    void dataAccessFailureKeepsLastValue() {
        when(runRepository.countQueuedAndAwaitingApproval())
                .thenReturn(Map.of(RunStatus.QUEUED, 4L, RunStatus.AWAITING_APPROVAL, 2L))
                .thenThrow(new DataAccessResourceFailureException("database down"));
        var refresher = refresher();
        refresher.refresh();

        refresher.refresh();

        assertThat(gauge("agent_runner.queue.depth")).isEqualTo(4.0);
        assertThat(gauge("agent_runner.runs.awaiting_approval")).isEqualTo(2.0);
    }

    private double gauge(final String name) {
        return meterRegistry.get(name).gauge().value();
    }
}
