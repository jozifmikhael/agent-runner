package dev.agentrunner.controlplane.run.dto;

import java.time.Instant;

import dev.agentrunner.controlplane.run.entity.Decision;
import dev.agentrunner.controlplane.run.entity.RunDecision;

public record DecisionResponse(Decision decision, String reviewer, String comment,
        Instant decidedAt) {

    public static DecisionResponse from(final RunDecision runDecision) {
        if (runDecision == null) {
            return null;
        }

        return new DecisionResponse(runDecision.decision(), runDecision.reviewer(),
                runDecision.comment(), runDecision.decidedAt());
    }
}
