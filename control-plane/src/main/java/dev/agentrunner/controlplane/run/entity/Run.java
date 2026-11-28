package dev.agentrunner.controlplane.run.entity;

import java.time.Instant;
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
    Instant updatedAt
){}
