package dev.agentrunner.controlplane.run.exception;

import java.time.Duration;

public class QueueFullException extends RuntimeException {

    private final Duration retryAfter;

    public QueueFullException(final int maxDepth, final Duration retryAfter) {
        super("The queue is full (%d queued runs); retry later".formatted(maxDepth));
        this.retryAfter = retryAfter;
    }

    public Duration retryAfter() {
        return retryAfter;
    }
}
