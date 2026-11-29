package dev.agentrunner.controlplane.run.dto;

import dev.agentrunner.controlplane.run.entity.StageUsage;
import dev.agentrunner.controlplane.run.validation.PostgresText;
import dev.agentrunner.controlplane.run.validation.TextLimits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

public record StageUsageRequest(
        @NotBlank @Size(max = TextLimits.MAX_MODEL_LENGTH) @PostgresText String model,
        @NotNull @PositiveOrZero Integer inputTokens,
        @NotNull @PositiveOrZero Integer outputTokens,
        @NotNull @PositiveOrZero Integer cacheReadInputTokens,
        @NotNull @PositiveOrZero Integer cacheCreationInputTokens) {
    public StageUsage toUsage() {
        return new StageUsage(model, inputTokens, outputTokens, cacheReadInputTokens,
                cacheCreationInputTokens);
    }
}
