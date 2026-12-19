package dev.agentrunner.controlplane.run.entity;

import java.time.Instant;
import java.util.UUID;

public record WorkerStatus(String workerId, boolean configured, WorkerState state,
        Instant lastSeenAt, UUID currentRunId, RunStage currentStage, int completedInWindow,
        int leasesLostInWindow) {
}
