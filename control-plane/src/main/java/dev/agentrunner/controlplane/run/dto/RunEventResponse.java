package dev.agentrunner.controlplane.run.dto;

import java.time.Instant;
import java.util.UUID;

import dev.agentrunner.controlplane.run.entity.RunEvent;
import dev.agentrunner.controlplane.run.entity.RunEventKind;
import dev.agentrunner.controlplane.run.entity.RunStage;

public record RunEventResponse(long id, UUID runId, RunEventKind kind, RunStage stage,
        String message, Instant createdAt) {
    public static RunEventResponse from(final RunEvent runEvent) {
        return new RunEventResponse(
                runEvent.id(),
                runEvent.runId(),
                runEvent.kind(),
                runEvent.stage(),
                runEvent.message(),
                runEvent.createdAt());
    }
}
