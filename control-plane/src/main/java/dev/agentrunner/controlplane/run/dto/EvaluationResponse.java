package dev.agentrunner.controlplane.run.dto;

import java.math.BigDecimal;
import java.util.List;

import dev.agentrunner.controlplane.run.entity.Evaluation;

public record EvaluationResponse(boolean passed, BigDecimal score, List<String> reasons) {

    public static EvaluationResponse from(final Evaluation evaluation) {
        if (evaluation == null) {
            return null;
        }

        return new EvaluationResponse(evaluation.passed(), evaluation.score(),
                evaluation.reasons());
    }
}
