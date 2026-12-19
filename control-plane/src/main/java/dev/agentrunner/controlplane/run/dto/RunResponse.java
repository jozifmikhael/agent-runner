package dev.agentrunner.controlplane.run.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import dev.agentrunner.controlplane.run.entity.Run;
import dev.agentrunner.controlplane.run.entity.RunPriority;
import dev.agentrunner.controlplane.run.entity.RunStage;
import dev.agentrunner.controlplane.run.entity.RunStatus;

public record RunResponse(UUID id,
        String task,
        RunStatus status,
        RunStage stage,
        int attempt,
        String workerId,
        Instant claimedAt,
        Instant leaseExpiresAt,
        Instant finishedAt,
        Instant createdAt,
        Instant updatedAt,
        RunPriority priority,
        List<String> tags,
        UUID retryOf) {
    public static RunResponse from(final Run run) {
        return new RunResponse(
                run.id(),
                run.task(),
                run.status(),
                run.stage(),
                run.attempt(),
                run.workerId(),
                run.claimedAt(),
                run.leaseExpiresAt(),
                run.finishedAt(),
                run.createdAt(),
                run.updatedAt(),
                run.priority(),
                run.tags(),
                run.retryOf());
    }
}
