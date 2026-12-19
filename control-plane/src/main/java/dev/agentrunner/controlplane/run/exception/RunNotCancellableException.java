package dev.agentrunner.controlplane.run.exception;

import java.util.UUID;

public class RunNotCancellableException extends RuntimeException {

    public RunNotCancellableException(final UUID runId) {
        super("Run %s is not queued or running".formatted(runId));
    }
}
