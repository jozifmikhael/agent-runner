package dev.agentrunner.controlplane.run.service;

import java.util.Comparator;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import dev.agentrunner.controlplane.run.entity.RunStats;
import dev.agentrunner.controlplane.run.entity.StageTiming;
import dev.agentrunner.controlplane.run.entity.StatsTotals;
import dev.agentrunner.controlplane.run.repository.RunStatsRepository;

@Service
public class RunStatsService {

    private final RunStatsRepository repository;

    public RunStatsService(final RunStatsRepository repository) {
        this.repository = repository;
    }

    // Every read sees one snapshot, so a run that finishes between two of them cannot be missing
    // from the queue and from the buckets at once.
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RunStats stats(final int hours) {
        repository.disableJitForTransaction();
        var buckets = repository.findBuckets(hours);
        var stages = repository.findStageTimings(hours)
                .stream()
                .sorted(Comparator.comparing(StageTiming::stage))
                .toList();

        return new RunStats(repository.now(), hours, repository.countQueue(), buckets,
                StatsTotals.of(buckets), stages, repository.sumTokens(hours));
    }
}
