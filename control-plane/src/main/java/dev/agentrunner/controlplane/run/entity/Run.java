package dev.agentrunner.controlplane.run.entity;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record Run(UUID id,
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
    UUID retryOf
){
    // The row mapper hands over a mutable list.
    public Run {
        tags = List.copyOf(tags);
    }
}
