package dev.agentrunner.controlplane.run.dto;

import java.time.Instant;
import java.util.UUID;

import dev.agentrunner.controlplane.run.entity.RunStage;
import dev.agentrunner.controlplane.run.entity.WorkerState;
import dev.agentrunner.controlplane.run.entity.WorkerStatus;

public record WorkerResponse(String workerId,
        boolean configured,
        WorkerState state,
        Instant lastSeenAt,
        UUID currentRunId,
        RunStage currentStage,
        int completedInWindow,
        int leasesLostInWindow) {
    public static WorkerResponse from(final WorkerStatus status) {
        return new WorkerResponse(
                status.workerId(),
                status.configured(),
                status.state(),
                status.lastSeenAt(),
                status.currentRunId(),
                status.currentStage(),
                status.completedInWindow(),
                status.leasesLostInWindow());
    }
}
