package dev.agentrunner.controlplane.run.dto;

import java.time.Instant;
import java.util.List;

import dev.agentrunner.controlplane.run.entity.RunStats;

public record RunStatsResponse(Instant generatedAt, int hours, StatsQueueResponse queue,
        List<StatsBucketResponse> buckets, StatsTotalsResponse totals,
        List<StageTimingResponse> stages, StatsTokensResponse tokens) {
    public static RunStatsResponse from(final RunStats stats) {
        var buckets = stats.buckets()
                .stream()
                .map(StatsBucketResponse::from)
                .toList();
        var stages = stats.stages()
                .stream()
                .map(StageTimingResponse::from)
                .toList();

        return new RunStatsResponse(stats.generatedAt(), stats.hours(),
                StatsQueueResponse.from(stats.queue()), buckets,
                StatsTotalsResponse.from(stats.totals()), stages,
                StatsTokensResponse.from(stats.tokens()));
    }
}
