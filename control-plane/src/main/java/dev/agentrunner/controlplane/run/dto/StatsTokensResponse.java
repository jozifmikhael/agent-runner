package dev.agentrunner.controlplane.run.dto;

import dev.agentrunner.controlplane.run.entity.TokenTotals;

public record StatsTokensResponse(long inputTokens, long outputTokens, long cacheReadInputTokens,
        long cacheCreationInputTokens, long runsWithUsage, long avgTokensPerRun) {
    public static StatsTokensResponse from(final TokenTotals totals) {
        return new StatsTokensResponse(totals.inputTokens(), totals.outputTokens(),
                totals.cacheReadInputTokens(), totals.cacheCreationInputTokens(),
                totals.runsWithUsage(), totals.avgTokensPerRun());
    }
}
