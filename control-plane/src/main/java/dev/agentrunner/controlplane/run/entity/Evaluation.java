package dev.agentrunner.controlplane.run.entity;

import java.math.BigDecimal;
import java.util.List;

public record Evaluation(boolean passed, BigDecimal score, List<String> reasons) {

    // Matches numeric(4,3) on runs.evaluation_score (V12).
    public static final int SCORE_SCALE = 3;
}
