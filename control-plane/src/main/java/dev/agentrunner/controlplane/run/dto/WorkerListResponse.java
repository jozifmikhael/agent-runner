package dev.agentrunner.controlplane.run.dto;

import java.time.Instant;
import java.util.List;

import dev.agentrunner.controlplane.run.entity.WorkerList;

public record WorkerListResponse(Instant generatedAt, long statsWindowSeconds,
        List<WorkerResponse> workers) {
    public static WorkerListResponse from(final WorkerList list) {
        var workers = list.workers()
                .stream()
                .map(WorkerResponse::from)
                .toList();

        return new WorkerListResponse(list.generatedAt(), list.statsWindow().toSeconds(),
                workers);
    }
}
