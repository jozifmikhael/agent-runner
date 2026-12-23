package dev.agentrunner.controlplane.run.entity;

import java.util.List;

public record StatsTotals(long submitted, long succeeded, long failed, long cancelled, long held) {

    // Summed from the buckets, not queried again, so the two can never disagree.
    public static StatsTotals of(final List<StatsBucket> buckets) {
        return new StatsTotals(
                buckets.stream().mapToLong(StatsBucket::submitted).sum(),
                buckets.stream().mapToLong(StatsBucket::succeeded).sum(),
                buckets.stream().mapToLong(StatsBucket::failed).sum(),
                buckets.stream().mapToLong(StatsBucket::cancelled).sum(),
                buckets.stream().mapToLong(StatsBucket::held).sum());
    }
}
