package dev.agentrunner.controlplane.run.dto;

import dev.agentrunner.controlplane.run.entity.RunStage;
import dev.agentrunner.controlplane.run.entity.StageTiming;

public record StageTimingResponse(RunStage stage, long count, long avgMillis, long p95Millis) {
    public static StageTimingResponse from(final StageTiming timing) {
        return new StageTimingResponse(timing.stage(), timing.count(), timing.avgMillis(),
                timing.p95Millis());
    }
}
