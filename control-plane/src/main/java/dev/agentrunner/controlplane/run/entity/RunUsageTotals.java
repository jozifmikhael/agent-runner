package dev.agentrunner.controlplane.run.entity;

public record RunUsageTotals(long inputTokens, long outputTokens, long cacheReadInputTokens,
        long cacheCreationInputTokens) {
}
