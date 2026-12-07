package dev.agentrunner.controlplane.run.service;

import java.math.BigDecimal;
import java.math.RoundingMode;

import org.springframework.stereotype.Component;

import dev.agentrunner.controlplane.run.config.GateProperties;
import dev.agentrunner.controlplane.run.entity.CompletionStatus;
import dev.agentrunner.controlplane.run.entity.Evaluation;
import dev.agentrunner.controlplane.run.entity.RunStatus;

// The one place a worker's completion becomes a run status: the worker's own verdict never
// decides it alone.
@Component
public class EvaluationGate {

    private final GateProperties gateProperties;

    public EvaluationGate(final GateProperties gateProperties) {
        this.gateProperties = gateProperties;
    }

    public RunStatus statusFor(final CompletionStatus status, final Evaluation evaluation) {
        if (status == CompletionStatus.FAILED) {
            return RunStatus.FAILED;
        }

        var meetsMinimum = evaluation.score().compareTo(gateProperties.minScore()) >= 0;

        return evaluation.passed() && meetsMinimum ? RunStatus.SUCCEEDED
                : RunStatus.AWAITING_APPROVAL;
    }

    // Numbers only: the reasons are model text and stay out of event messages.
    public String heldMessage(final Evaluation evaluation) {
        return "passed=%s score=%s min-score=%s".formatted(evaluation.passed(),
                plain(evaluation.score()), plain(gateProperties.minScore()));
    }

    private static String plain(final BigDecimal value) {
        return value.setScale(Evaluation.SCORE_SCALE, RoundingMode.HALF_EVEN).toPlainString();
    }
}
