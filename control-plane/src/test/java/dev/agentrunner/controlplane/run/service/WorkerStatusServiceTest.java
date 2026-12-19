package dev.agentrunner.controlplane.run.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import dev.agentrunner.controlplane.auth.ApiKeyRegistry;
import dev.agentrunner.controlplane.run.config.WorkersProperties;
import dev.agentrunner.controlplane.run.entity.RunStage;
import dev.agentrunner.controlplane.run.entity.WorkerActivity;
import dev.agentrunner.controlplane.run.entity.WorkerState;
import dev.agentrunner.controlplane.run.entity.WorkerStatus;
import dev.agentrunner.controlplane.run.repository.WorkerPresenceRepository;

@ExtendWith(MockitoExtension.class)
class WorkerStatusServiceTest {

    private static final Duration OFFLINE_AFTER = Duration.ofSeconds(75);
    private static final Duration STATS_WINDOW = Duration.ofHours(24);
    private static final Instant GENERATED_AT = Instant.parse("2026-12-19T12:00:00Z");

    @Mock
    private WorkerPresenceRepository repository;

    @Mock
    private ApiKeyRegistry registry;

    private WorkerStatusService service;

    @BeforeEach
    void createService() {
        service = new WorkerStatusService(repository, registry,
                new WorkersProperties(OFFLINE_AFTER, STATS_WINDOW));
        when(repository.now()).thenReturn(GENERATED_AT);
    }

    @Test
    void lastSeenExactlyOfflineAfterAgoIsNotOffline() {
        givenRows(activity("a", GENERATED_AT.minus(OFFLINE_AFTER), null));

        assertThat(onlyWorker().state()).isEqualTo(WorkerState.IDLE);
    }

    @Test
    void lastSeenOneMilliPastOfflineAfterIsOffline() {
        givenRows(activity("a", GENERATED_AT.minus(OFFLINE_AFTER).minusMillis(1), null));

        assertThat(onlyWorker().state()).isEqualTo(WorkerState.OFFLINE);
    }

    @Test
    void nullLastSeenIsOffline() {
        givenRows(activity("a", null, null));

        assertThat(onlyWorker().state()).isEqualTo(WorkerState.OFFLINE);
    }

    @Test
    void freshWorkerHoldingARunIsBusy() {
        var runId = UUID.randomUUID();
        givenRows(activity("a", GENERATED_AT, runId));

        var worker = onlyWorker();

        assertThat(worker.state()).isEqualTo(WorkerState.BUSY);
        assertThat(worker.currentRunId()).isEqualTo(runId);
        assertThat(worker.currentStage()).isEqualTo(RunStage.PLAN);
    }

    @Test
    void staleWorkerHoldingARunIsOfflineWithItsRun() {
        var runId = UUID.randomUUID();
        givenRows(activity("a", GENERATED_AT.minus(Duration.ofMinutes(2)), runId));

        var worker = onlyWorker();

        assertThat(worker.state()).isEqualTo(WorkerState.OFFLINE);
        assertThat(worker.currentRunId()).isEqualTo(runId);
        assertThat(worker.currentStage()).isEqualTo(RunStage.PLAN);
    }

    @Test
    void configuredIdWithoutRowIsAddedOfflineAndSorted() {
        when(registry.workerIds()).thenReturn(List.of("b", "a"));
        when(repository.findActivity(STATS_WINDOW.toMillis())).thenReturn(List.of(
                activity("a", GENERATED_AT, null), activity("c", GENERATED_AT, null)));

        var list = service.list();

        assertThat(list.generatedAt()).isEqualTo(GENERATED_AT);
        assertThat(list.statsWindow()).isEqualTo(STATS_WINDOW);
        assertThat(list.workers()).containsExactly(
                new WorkerStatus("a", true, WorkerState.IDLE, GENERATED_AT, null, null, 3, 1),
                new WorkerStatus("b", true, WorkerState.OFFLINE, null, null, null, 0, 0),
                new WorkerStatus("c", false, WorkerState.IDLE, GENERATED_AT, null, null, 3, 1));
    }

    private void givenRows(final WorkerActivity... rows) {
        when(registry.workerIds()).thenReturn(List.of());
        when(repository.findActivity(STATS_WINDOW.toMillis())).thenReturn(List.of(rows));
    }

    private WorkerStatus onlyWorker() {
        var workers = service.list().workers();
        assertThat(workers).hasSize(1);

        return workers.get(0);
    }

    // The stage is set only with a run: a worker without one has no stage.
    private static WorkerActivity activity(final String workerId, final Instant lastSeenAt,
            final UUID runId) {
        return new WorkerActivity(workerId, lastSeenAt, runId,
                runId == null ? null : RunStage.PLAN, 3, 1);
    }
}
