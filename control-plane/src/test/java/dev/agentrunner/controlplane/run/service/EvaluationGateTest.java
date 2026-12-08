package dev.agentrunner.controlplane.run.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.agentrunner.controlplane.run.config.GateProperties;
import dev.agentrunner.controlplane.run.entity.CompletionStatus;
import dev.agentrunner.controlplane.run.entity.Evaluation;
import dev.agentrunner.controlplane.run.entity.RunStatus;

class EvaluationGateTest {

    private final EvaluationGate gate = new EvaluationGate(
            new GateProperties(new BigDecimal("0.800")));

    @ParameterizedTest
    @CsvSource({ "true, 0.800, SUCCEEDED", "true, 0.900, SUCCEEDED",
            "true, 0.799, AWAITING_APPROVAL", "false, 1.000, AWAITING_APPROVAL",
            "false, 0.100, AWAITING_APPROVAL" })
    void aSucceededCompletionIsGatedOnPassedAndScore(final boolean passed, final String score,
            final RunStatus expected) {
        var evaluation = new Evaluation(passed, new BigDecimal(score), List.of());

        assertThat(gate.statusFor(CompletionStatus.SUCCEEDED, evaluation)).isEqualTo(expected);
    }

    @Test
    void aFailedCompletionIsFailedWithoutAnEvaluation() {
        assertThat(gate.statusFor(CompletionStatus.FAILED, null)).isEqualTo(RunStatus.FAILED);
    }

    @Test
    void heldMessageNamesPassedScoreAndMinimum() {
        var evaluation = new Evaluation(false, new BigDecimal("0.420"), List.of("secret"));

        assertThat(gate.heldMessage(evaluation))
                .isEqualTo("passed=false score=0.420 min-score=0.800");
    }

    @Test
    void heldMessagePrintsAConfiguredShortMinimumWithThreeDecimals() {
        var shortGate = new EvaluationGate(new GateProperties(new BigDecimal("0.8")));
        var evaluation = new Evaluation(false, new BigDecimal("0.5"), List.of());

        assertThat(shortGate.heldMessage(evaluation))
                .isEqualTo("passed=false score=0.500 min-score=0.800");
    }
}
