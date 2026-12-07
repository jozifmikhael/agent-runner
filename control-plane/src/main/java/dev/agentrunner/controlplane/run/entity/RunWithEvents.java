package dev.agentrunner.controlplane.run.entity;

import java.util.List;

// result, evaluation and usage are null when the run has none; usage totals every attempt.
public record RunWithEvents(Run run, String result, Evaluation evaluation, RunUsageTotals usage,
        List<RunEvent> events) {
}
