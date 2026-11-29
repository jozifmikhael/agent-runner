package dev.agentrunner.controlplane.run.dto;

import dev.agentrunner.controlplane.run.entity.RunUsageTotals;

public record RunUsageResponse(long inputTokens, long outputTokens, long cacheReadInputTokens,
        long cacheCreationInputTokens) {
    public static RunUsageResponse from(final RunUsageTotals totals) {
        if (totals == null) {
            return null;
        }

        return new RunUsageResponse(
                totals.inputTokens(),
                totals.outputTokens(),
                totals.cacheReadInputTokens(),
                totals.cacheCreationInputTokens());
    }
}
