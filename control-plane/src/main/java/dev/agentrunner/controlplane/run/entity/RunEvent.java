package dev.agentrunner.controlplane.run.entity;

import java.time.Instant;
import java.util.UUID;

public record RunEvent(long id, UUID runId, RunEventKind kind, RunStage stage, String message,
        String output, String model, Integer inputTokens, Integer outputTokens,
        Integer cacheReadInputTokens, Integer cacheCreationInputTokens, Integer attempt, String workerId,
        Instant createdAt) {
}
