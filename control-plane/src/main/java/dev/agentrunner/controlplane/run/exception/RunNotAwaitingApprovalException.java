package dev.agentrunner.controlplane.run.exception;

import java.util.UUID;

public class RunNotAwaitingApprovalException extends RuntimeException {

    public RunNotAwaitingApprovalException(final UUID runId) {
        super("Run %s is not awaiting approval".formatted(runId));
    }
}
