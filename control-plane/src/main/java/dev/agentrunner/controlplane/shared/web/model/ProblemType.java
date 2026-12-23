package dev.agentrunner.controlplane.shared.web.model;

import java.net.URI;

import org.springframework.http.ProblemDetail;

/**
 * The stable, machine-readable identity of each error. Clients branch on {@code type}, never on
 * {@code detail}, so a slug is part of the API: renaming one is a breaking change.
 */
public enum ProblemType {
    RUN_NOT_FOUND("run-not-found"),
    RUN_NOT_HELD("run-not-held"),
    RUN_NOT_AWAITING_APPROVAL("run-not-awaiting-approval"),
    RUN_NOT_CANCELLABLE("run-not-cancellable"),
    RUN_NOT_FINISHED("run-not-finished"),
    TEMPLATE_NOT_FOUND("template-not-found"),
    TEMPLATE_NAME_TAKEN("template-name-taken"),
    TEMPLATE_LIMIT_REACHED("template-limit-reached"),
    VALIDATION_FAILED("validation-failed"),
    IDEMPOTENCY_KEY_REUSED("idempotency-key-reused"),
    QUEUE_FULL("queue-full"),
    RATE_LIMITED("rate-limited"),
    PAYLOAD_TOO_LARGE("payload-too-large"),
    LENGTH_REQUIRED("length-required"),
    UNAUTHENTICATED("unauthenticated"),
    FORBIDDEN("forbidden"),
    INTERNAL_ERROR("internal-error");

    private static final String URN_PREFIX = "urn:agent-runner:problem:";

    private final URI type;

    ProblemType(final String slug) {
        this.type = URI.create(URN_PREFIX + slug);
    }

    public URI uri() {
        return type;
    }

    public ProblemDetail applyTo(final ProblemDetail problemDetail) {
        problemDetail.setType(type);

        return problemDetail;
    }
}
