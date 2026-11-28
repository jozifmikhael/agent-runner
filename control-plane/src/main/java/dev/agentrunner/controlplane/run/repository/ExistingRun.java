package dev.agentrunner.controlplane.run.repository;

import dev.agentrunner.controlplane.run.entity.Run;

// A run found by idempotency key, with the hash stored for it, so a replay can be checked against
// the current request without a second query.
public record ExistingRun(Run run, String requestHash) {
}
