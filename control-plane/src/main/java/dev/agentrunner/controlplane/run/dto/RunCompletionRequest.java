package dev.agentrunner.controlplane.run.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;

import dev.agentrunner.controlplane.run.entity.CompletionStatus;
import dev.agentrunner.controlplane.run.validation.PostgresText;
import dev.agentrunner.controlplane.run.validation.TextLimits;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

public record RunCompletionRequest(@NotNull @Positive Integer attempt,
        @NotNull CompletionStatus status,
        @Size(max = TextLimits.MAX_MESSAGE_LENGTH) @PostgresText String message,
        @Size(max = TextLimits.MAX_OUTPUT_LENGTH) @PostgresText String result,
        @Valid EvaluationRequest evaluation) {
    public RunCompletionRequest(final Integer attempt, final CompletionStatus status) {
        this(attempt, status, null, null, null);
    }

    public RunCompletionRequest(final Integer attempt, final CompletionStatus status,
            final EvaluationRequest evaluation) {
        this(attempt, status, null, null, evaluation);
    }

    // A null status is already a violation of its own; reporting these too would only add noise.
    @JsonIgnore
    @AssertTrue(message = "evaluation is required on succeeded completions")
    public boolean isEvaluationPresentOnSucceeded() {
        return status != CompletionStatus.SUCCEEDED || evaluation != null;
    }

    @JsonIgnore
    @AssertTrue(message = "evaluation is only allowed on succeeded completions")
    public boolean isEvaluationOnlyOnSucceeded() {
        return status != CompletionStatus.FAILED || evaluation == null;
    }
}
