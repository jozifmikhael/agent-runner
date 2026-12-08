package dev.agentrunner.controlplane.run.dto;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

import dev.agentrunner.controlplane.run.entity.Evaluation;
import dev.agentrunner.controlplane.run.validation.PostgresText;
import dev.agentrunner.controlplane.run.validation.TextLimits;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record EvaluationRequest(@NotNull Boolean passed,
        @NotNull @DecimalMin("0.0") @DecimalMax("1.0") Double score,
        @NotNull @Size(max = TextLimits.MAX_REASONS) List<@NotNull @Size(
                max = TextLimits.MAX_REASON_LENGTH) @PostgresText String> reasons) {

    // Built from the double, never from request text: setScale on a BigDecimal parsed from
    // "1e-999999999" would compute a power of ten that large. valueOf uses the shortest decimal
    // form, so 0.7995 stays 0.7995 and HALF_EVEN then rounds it to 0.800.
    public Evaluation toEvaluation() {
        var rounded = BigDecimal.valueOf(score)
                .setScale(Evaluation.SCORE_SCALE, RoundingMode.HALF_EVEN);

        return new Evaluation(passed, rounded, List.copyOf(reasons));
    }
}
