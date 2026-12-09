package dev.agentrunner.controlplane.run.dto;

import dev.agentrunner.controlplane.run.entity.Decision;
import dev.agentrunner.controlplane.run.validation.PostgresText;
import dev.agentrunner.controlplane.run.validation.Reviewer;
import dev.agentrunner.controlplane.run.validation.TextLimits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record RunDecisionRequest(@NotNull Decision decision, @NotNull @Reviewer String reviewer,
        @Size(max = TextLimits.MAX_COMMENT_LENGTH) @PostgresText String comment) {
}
