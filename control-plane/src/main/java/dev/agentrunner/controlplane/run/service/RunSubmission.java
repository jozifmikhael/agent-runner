package dev.agentrunner.controlplane.run.service;

import dev.agentrunner.controlplane.run.entity.Run;

// Tells the controller whether to answer 201 (new run) or 200 (idempotent replay).
public record RunSubmission(Run run, boolean created) {
}
