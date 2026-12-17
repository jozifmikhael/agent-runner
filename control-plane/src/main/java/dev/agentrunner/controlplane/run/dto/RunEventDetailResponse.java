package dev.agentrunner.controlplane.run.dto;

import java.time.Instant;
import java.util.UUID;

import dev.agentrunner.controlplane.run.entity.RunEvent;
import dev.agentrunner.controlplane.run.entity.RunEventKind;
import dev.agentrunner.controlplane.run.entity.RunStage;

public record RunEventDetailResponse(long id, UUID runId, RunEventKind kind, RunStage stage,
        String message, String output, StageUsageResponse usage, Integer attempt,
        String workerId, Instant createdAt) {
    public static RunEventDetailResponse from(final RunEvent runEvent) {
        return new RunEventDetailResponse(
                runEvent.id(),
                runEvent.runId(),
                runEvent.kind(),
                runEvent.stage(),
                runEvent.message(),
                runEvent.output(),
                StageUsageResponse.from(runEvent),
                runEvent.attempt(),
                runEvent.workerId(),
                runEvent.createdAt());
    }
}
