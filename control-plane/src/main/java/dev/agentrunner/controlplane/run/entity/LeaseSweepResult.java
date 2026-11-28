package dev.agentrunner.controlplane.run.entity;

import java.util.UUID;

// One row per run the sweep touched: its id and the status it landed in, for the sweep's log line.
public record LeaseSweepResult(UUID id, RunStatus status) {
}
