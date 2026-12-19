package dev.agentrunner.controlplane.run.service;

import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import dev.agentrunner.controlplane.auth.ApiKeyRegistry;
import dev.agentrunner.controlplane.run.config.WorkersProperties;
import dev.agentrunner.controlplane.run.entity.WorkerActivity;
import dev.agentrunner.controlplane.run.entity.WorkerList;
import dev.agentrunner.controlplane.run.entity.WorkerState;
import dev.agentrunner.controlplane.run.entity.WorkerStatus;
import dev.agentrunner.controlplane.run.repository.WorkerPresenceRepository;

@Service
public class WorkerStatusService {

    private final WorkerPresenceRepository repository;
    private final ApiKeyRegistry registry;
    private final WorkersProperties properties;

    public WorkerStatusService(final WorkerPresenceRepository repository,
            final ApiKeyRegistry registry, final WorkersProperties properties) {
        this.repository = repository;
        this.registry = registry;
        this.properties = properties;
    }

    // Single statement, so no @Transactional.
    public void touch(final String workerId) {
        repository.touch(workerId);
    }

    // Read-only so now() (the transaction start) and findActivity's now() are one instant, and
    // the state is derived against the same clock that stamped last_seen_at.
    @Transactional(readOnly = true)
    public WorkerList list() {
        var generatedAt = repository.now();
        var activity = repository.findActivity(properties.statsWindow().toMillis());
        var configuredIds = registry.workerIds();

        var statuses = new HashMap<String, WorkerStatus>();
        for (var row : activity) {
            statuses.put(row.workerId(), status(row, configuredIds.contains(row.workerId()),
                    generatedAt));
        }
        for (var workerId : configuredIds) {
            statuses.computeIfAbsent(workerId, WorkerStatusService::neverSeen);
        }

        return new WorkerList(generatedAt, properties.statsWindow(), sorted(statuses));
    }

    private WorkerStatus status(final WorkerActivity row, final boolean configured,
            final Instant generatedAt) {
        return new WorkerStatus(row.workerId(), configured, state(row, generatedAt),
                row.lastSeenAt(), row.currentRunId(), row.currentStage(),
                row.completedInWindow(), row.leasesLostInWindow());
    }

    // Exactly offline-after old is still seen: only an older last-seen is offline.
    private WorkerState state(final WorkerActivity row, final Instant generatedAt) {
        var offlineBefore = generatedAt.minus(properties.offlineAfter());
        if (row.lastSeenAt() == null || row.lastSeenAt().isBefore(offlineBefore)) {
            return WorkerState.OFFLINE;
        }

        return row.currentRunId() == null ? WorkerState.IDLE : WorkerState.BUSY;
    }

    private static WorkerStatus neverSeen(final String workerId) {
        return new WorkerStatus(workerId, true, WorkerState.OFFLINE, null, null, null, 0, 0);
    }

    private static List<WorkerStatus> sorted(final Map<String, WorkerStatus> statuses) {
        return statuses.values()
                .stream()
                .sorted(Comparator.comparing(WorkerStatus::workerId))
                .toList();
    }
}
