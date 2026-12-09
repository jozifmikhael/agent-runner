package dev.agentrunner.controlplane.run.dto;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonUnwrapped;

import dev.agentrunner.controlplane.run.entity.RunWithEvents;

public record RunDetailResponse(@JsonUnwrapped RunResponse run, String result,
        EvaluationResponse evaluation, DecisionResponse decision, RunUsageResponse usage,
        List<RunEventDetailResponse> events) {
    public static RunDetailResponse from(final RunWithEvents runWithEvents) {
        var events = runWithEvents.events()
                .stream()
                .map(RunEventDetailResponse::from)
                .toList();

        return new RunDetailResponse(RunResponse.from(runWithEvents.run()),
                runWithEvents.result(), EvaluationResponse.from(runWithEvents.evaluation()),
                DecisionResponse.from(runWithEvents.decision()),
                RunUsageResponse.from(runWithEvents.usage()), events);
    }
}
