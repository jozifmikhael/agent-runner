package dev.agentrunner.controlplane.run.entity;

import java.time.Instant;
import java.util.UUID;

// One worker_presence row with its newest RUNNING run and its event counts; the state is derived
// from it by WorkerStatusService.
public record WorkerActivity(String workerId, Instant lastSeenAt, UUID currentRunId,
        RunStage currentStage, int completedInWindow, int leasesLostInWindow) {
}
