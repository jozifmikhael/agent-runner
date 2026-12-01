package dev.agentrunner.controlplane.run.dto;

import dev.agentrunner.controlplane.run.entity.RunEvent;

public record StageUsageResponse(String model, int inputTokens, int outputTokens,
        int cacheReadInputTokens, int cacheCreationInputTokens) {
    // Null for events that report no usage: the columns are all null or all set.
    public static StageUsageResponse from(final RunEvent runEvent) {
        if (runEvent.model() == null) {
            return null;
        }

        return new StageUsageResponse(
                runEvent.model(),
                runEvent.inputTokens(),
                runEvent.outputTokens(),
                runEvent.cacheReadInputTokens(),
                runEvent.cacheCreationInputTokens());
    }
}
