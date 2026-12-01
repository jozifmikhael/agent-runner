package dev.agentrunner.controlplane.run.entity;

public record NewStageEvent(WorkerEventKind kind, RunStage stage, String message, String output,
        StageUsage usage) {
}
