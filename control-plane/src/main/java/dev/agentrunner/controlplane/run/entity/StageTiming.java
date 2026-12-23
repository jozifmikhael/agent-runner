package dev.agentrunner.controlplane.run.entity;

public record StageTiming(RunStage stage, long count, long avgMillis, long p95Millis) {
}
