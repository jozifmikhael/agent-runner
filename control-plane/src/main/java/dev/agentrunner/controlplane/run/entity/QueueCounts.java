package dev.agentrunner.controlplane.run.entity;

public record QueueCounts(long queued, long running, long awaitingApproval) {
}
