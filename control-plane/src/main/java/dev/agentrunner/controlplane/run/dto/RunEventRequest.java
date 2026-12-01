package dev.agentrunner.controlplane.run.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;

import dev.agentrunner.controlplane.run.entity.NewStageEvent;
import dev.agentrunner.controlplane.run.entity.RunStage;
import dev.agentrunner.controlplane.run.entity.WorkerEventKind;
import dev.agentrunner.controlplane.run.validation.PostgresText;
import dev.agentrunner.controlplane.run.validation.TextLimits;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

public record RunEventRequest(
        @NotNull @Positive Integer attempt,
        WorkerEventKind kind,
        @NotNull RunStage stage,
        @Size(max = TextLimits.MAX_MESSAGE_LENGTH) @PostgresText String message,
        @Size(max = TextLimits.MAX_OUTPUT_LENGTH) @PostgresText String output,
        @Valid StageUsageRequest usage) {

    public RunEventRequest(final Integer attempt, final RunStage stage, final String message) {
        this(attempt, null, stage, message, null, null);
    }

    @JsonIgnore
    public WorkerEventKind effectiveKind() {
        return kind == null ? WorkerEventKind.STAGE_STARTED : kind;
    }

    @JsonIgnore
    @AssertTrue(message = "output is only allowed on stage_completed events")
    public boolean isOutputOnlyOnStageCompleted() {
        return output == null || effectiveKind() == WorkerEventKind.STAGE_COMPLETED;
    }

    @JsonIgnore
    @AssertTrue(message = "usage is only allowed on stage_completed events")
    public boolean isUsageOnlyOnStageCompleted() {
        return usage == null || effectiveKind() == WorkerEventKind.STAGE_COMPLETED;
    }

    public NewStageEvent toNewEvent() {
        return new NewStageEvent(effectiveKind(), stage, message, output,
                usage == null ? null : usage.toUsage());
    }
}
