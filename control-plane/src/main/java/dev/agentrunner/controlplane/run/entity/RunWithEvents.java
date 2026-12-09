package dev.agentrunner.controlplane.run.entity;

import java.util.List;

// result, evaluation, decision and usage are null when the run has none; usage totals every
// attempt.
public record RunWithEvents(Run run, String result, Evaluation evaluation, RunDecision decision,
        RunUsageTotals usage, List<RunEvent> events) {
}
