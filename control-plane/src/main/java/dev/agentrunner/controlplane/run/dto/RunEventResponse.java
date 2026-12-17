package dev.agentrunner.controlplane.run.dto;

import java.time.Instant;
import java.util.UUID;

import dev.agentrunner.controlplane.run.entity.RunEvent;
import dev.agentrunner.controlplane.run.entity.RunEventKind;
import dev.agentrunner.controlplane.run.entity.RunStage;

// No output: the stream carries every event to every client, so it stays small.
public record RunEventResponse(long id, UUID runId, RunEventKind kind, RunStage stage,
        String message, StageUsageResponse usage, Integer attempt,
        String workerId, Instant createdAt) {
    public static RunEventResponse from(final RunEvent runEvent) {
        return new RunEventResponse(
                runEvent.id(),
                runEvent.runId(),
                runEvent.kind(),
                runEvent.stage(),
                runEvent.message(),
                StageUsageResponse.from(runEvent),
                runEvent.attempt(),
                runEvent.workerId(),
                runEvent.createdAt());
    }
}
