package dev.agentrunner.controlplane.run.exception;

public class IdempotencyKeyConflictException extends RuntimeException {

    public IdempotencyKeyConflictException() {
        super("Idempotency-Key reused with a different request");
    }
}
