package dev.agentrunner.controlplane.run.dto;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class EvaluationRequestTest {

    @ParameterizedTest
    @CsvSource({ "0.7995, 0.800", "0.8005, 0.800", "0.0005, 0.000", "0.7994, 0.799",
            "-0.0, 0.000" })
    void toEvaluationRoundsHalfEvenToThreeDecimals(final double score, final String expected) {
        var evaluation = new EvaluationRequest(true, score, List.of()).toEvaluation();

        assertThat(evaluation.score()).isEqualByComparingTo(expected);
        assertThat(evaluation.score().scale()).isEqualTo(3);
    }

    @ParameterizedTest
    @CsvSource({ "4.9E-324, 0.000" })
    void aTinyScoreRoundsToZeroWithoutBlowingUp(final double score, final String expected) {
        var evaluation = new EvaluationRequest(true, score, List.of()).toEvaluation();

        assertThat(evaluation.score()).isEqualByComparingTo(expected);
    }
}
