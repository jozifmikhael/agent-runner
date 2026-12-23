package dev.agentrunner.controlplane.run.entity;

public record TokenTotals(long inputTokens, long outputTokens, long cacheReadInputTokens,
        long cacheCreationInputTokens, long runsWithUsage) {

    public long avgTokensPerRun() {
        return runsWithUsage == 0 ? 0 : (inputTokens + outputTokens) / runsWithUsage;
    }
}
