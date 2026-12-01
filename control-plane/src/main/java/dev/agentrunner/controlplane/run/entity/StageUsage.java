package dev.agentrunner.controlplane.run.entity;

public record StageUsage(String model, int inputTokens, int outputTokens,
        int cacheReadInputTokens, int cacheCreationInputTokens) {
}
