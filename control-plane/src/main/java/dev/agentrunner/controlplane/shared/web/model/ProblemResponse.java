package dev.agentrunner.controlplane.shared.web.model;

import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Describes an error body in the OpenAPI document only. At runtime errors are Spring's
 * {@code ProblemDetail}, whose {@code errors} extension springdoc cannot see, and whose
 * {@code type} must list our slugs (see {@code OpenApiConfig}).
 */
public record ProblemResponse(
        @Schema(description = "Stable identifier of the error; branch on this, never on detail")
        String type,
        String title,
        int status,
        String detail,
        String instance,
        @Schema(description = "Present on validation-failed: one entry per invalid field")
        List<FieldViolation> errors) {
}
