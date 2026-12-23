package dev.agentrunner.controlplane.template.exception;

public class TemplateLimitReachedException extends RuntimeException {

    public TemplateLimitReachedException(final int limit) {
        super("At most %d templates can be stored".formatted(limit));
    }
}
