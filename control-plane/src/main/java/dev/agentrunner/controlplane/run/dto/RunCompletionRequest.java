package dev.agentrunner.controlplane.run.dto;

import dev.agentrunner.controlplane.run.entity.CompletionStatus;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

public record RunCompletionRequest(@NotNull @Positive Integer attempt,
        @NotNull CompletionStatus status) {
}
