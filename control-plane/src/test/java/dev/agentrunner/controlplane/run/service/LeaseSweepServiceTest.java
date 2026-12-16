package dev.agentrunner.controlplane.run.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import dev.agentrunner.controlplane.run.config.LeaseProperties;
import dev.agentrunner.controlplane.run.entity.LeaseSweepResult;
import dev.agentrunner.controlplane.run.entity.RunStatus;
import dev.agentrunner.controlplane.run.metrics.RunMetrics;
import dev.agentrunner.controlplane.run.repository.RunRepository;

@ExtendWith(MockitoExtension.class)
class LeaseSweepServiceTest {

    private static final int MAX_ATTEMPTS = 3;

    @Mock
    private RunRepository runRepository;

    @Mock
    private LeaseProperties leaseProperties;

    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

    @Test
    void requeuedAndFailedOutcomesAreCounted() {
        when(leaseProperties.maxAttempts()).thenReturn(MAX_ATTEMPTS);
        when(runRepository.sweepExpiredLeases(MAX_ATTEMPTS)).thenReturn(List.of(
                new LeaseSweepResult(UUID.randomUUID(), RunStatus.QUEUED),
                new LeaseSweepResult(UUID.randomUUID(), RunStatus.QUEUED),
                new LeaseSweepResult(UUID.randomUUID(), RunStatus.FAILED)));
        var service = new LeaseSweepService(runRepository, leaseProperties,
                new RunMetrics(meterRegistry));

        service.sweepExpiredLeases();

        assertThat(count("agent_runner.lease.expirations", "outcome", "requeued"))
                .isEqualTo(2.0);
        assertThat(count("agent_runner.lease.expirations", "outcome", "failed")).isEqualTo(1.0);
        assertThat(count("agent_runner.runs.finished", "status", "failed")).isEqualTo(1.0);
        assertThat(count("agent_runner.runs.finished", "status", "succeeded")).isZero();
    }

    private double count(final String name, final String... tags) {
        var counter = meterRegistry.find(name).tags(tags).counter();

        return counter == null ? 0.0 : counter.count();
    }
}
