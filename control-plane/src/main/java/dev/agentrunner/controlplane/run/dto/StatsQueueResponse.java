package dev.agentrunner.controlplane.run.dto;

import dev.agentrunner.controlplane.run.entity.QueueCounts;

public record StatsQueueResponse(long queued, long running, long awaitingApproval) {
    public static StatsQueueResponse from(final QueueCounts counts) {
        return new StatsQueueResponse(counts.queued(), counts.running(),
                counts.awaitingApproval());
    }
}
