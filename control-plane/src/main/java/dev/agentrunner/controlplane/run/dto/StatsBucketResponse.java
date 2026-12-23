package dev.agentrunner.controlplane.run.dto;

import java.time.Instant;

import dev.agentrunner.controlplane.run.entity.StatsBucket;

public record StatsBucketResponse(Instant hourStart, long submitted, long succeeded, long failed,
        long cancelled, long held) {
    public static StatsBucketResponse from(final StatsBucket bucket) {
        return new StatsBucketResponse(bucket.hourStart(), bucket.submitted(), bucket.succeeded(),
                bucket.failed(), bucket.cancelled(), bucket.held());
    }
}
