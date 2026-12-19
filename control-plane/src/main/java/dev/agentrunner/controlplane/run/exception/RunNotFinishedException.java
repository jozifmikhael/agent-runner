package dev.agentrunner.controlplane.run.exception;

import java.util.UUID;

public class RunNotFinishedException extends RuntimeException {

    public RunNotFinishedException(final UUID runId) {
        super("Run %s is not succeeded, failed or cancelled".formatted(runId));
    }
}
