package dev.agentrunner.controlplane.run.entity;

import java.time.Instant;
import java.util.List;

public record RunStats(Instant generatedAt, int hours, QueueCounts queue,
        List<StatsBucket> buckets, StatsTotals totals, List<StageTiming> stages,
        TokenTotals tokens) {
}
