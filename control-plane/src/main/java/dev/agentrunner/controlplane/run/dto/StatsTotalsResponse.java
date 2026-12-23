package dev.agentrunner.controlplane.run.dto;

import dev.agentrunner.controlplane.run.entity.StatsTotals;

public record StatsTotalsResponse(long submitted, long succeeded, long failed, long cancelled,
        long held) {
    public static StatsTotalsResponse from(final StatsTotals totals) {
        return new StatsTotalsResponse(totals.submitted(), totals.succeeded(), totals.failed(),
                totals.cancelled(), totals.held());
    }
}
