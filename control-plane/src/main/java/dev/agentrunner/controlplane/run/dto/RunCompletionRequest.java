package dev.agentrunner.controlplane.run.dto;

import dev.agentrunner.controlplane.run.entity.CompletionStatus;
import dev.agentrunner.controlplane.run.validation.PostgresText;
import dev.agentrunner.controlplane.run.validation.TextLimits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

public record RunCompletionRequest(@NotNull @Positive Integer attempt,
        @NotNull CompletionStatus status,
        @Size(max = TextLimits.MAX_MESSAGE_LENGTH) @PostgresText String message,
        @Size(max = TextLimits.MAX_OUTPUT_LENGTH) @PostgresText String result) {
    public RunCompletionRequest(final Integer attempt, final CompletionStatus status) {
        this(attempt, status, null, null);
    }
}
