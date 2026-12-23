package dev.agentrunner.controlplane.shared.web.model;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;

/**
 * One annotation per error status, so an endpoint lists the problems it can return without
 * repeating the problem+json body each time. Documentation only: the status itself comes from
 * {@code GlobalExceptionHandler} or a servlet filter.
 */
public final class ProblemResponses {

    private static final String PROBLEM_JSON = "application/problem+json";

    private ProblemResponses() {
    }

    @Target({ ElementType.METHOD, ElementType.ANNOTATION_TYPE })
    @Retention(RetentionPolicy.RUNTIME)
    @ApiResponse(responseCode = "400", description = "validation-failed",
            content = @Content(mediaType = PROBLEM_JSON,
                    schema = @Schema(implementation = ProblemResponse.class)))
    public @interface BadRequest {
    }

    @Target({ ElementType.METHOD, ElementType.ANNOTATION_TYPE })
    @Retention(RetentionPolicy.RUNTIME)
    @ApiResponse(responseCode = "404", description = "run-not-found",
            content = @Content(mediaType = PROBLEM_JSON,
                    schema = @Schema(implementation = ProblemResponse.class)))
    public @interface NotFound {
    }

    @Target({ ElementType.METHOD, ElementType.ANNOTATION_TYPE })
    @Retention(RetentionPolicy.RUNTIME)
    @ApiResponse(responseCode = "409", description = "run-not-held",
            content = @Content(mediaType = PROBLEM_JSON,
                    schema = @Schema(implementation = ProblemResponse.class)))
    public @interface Conflict {
    }

    @Target({ ElementType.METHOD, ElementType.ANNOTATION_TYPE })
    @Retention(RetentionPolicy.RUNTIME)
    @ApiResponse(responseCode = "409", description = "run-not-awaiting-approval",
            content = @Content(mediaType = PROBLEM_JSON,
                    schema = @Schema(implementation = ProblemResponse.class)))
    public @interface NotAwaitingApproval {
    }

    @Target({ ElementType.METHOD, ElementType.ANNOTATION_TYPE })
    @Retention(RetentionPolicy.RUNTIME)
    @ApiResponse(responseCode = "409", description = "run-not-cancellable",
            content = @Content(mediaType = PROBLEM_JSON,
                    schema = @Schema(implementation = ProblemResponse.class)))
    public @interface NotCancellable {
    }

    @Target({ ElementType.METHOD, ElementType.ANNOTATION_TYPE })
    @Retention(RetentionPolicy.RUNTIME)
    @ApiResponse(responseCode = "409", description = "run-not-finished",
            content = @Content(mediaType = PROBLEM_JSON,
                    schema = @Schema(implementation = ProblemResponse.class)))
    public @interface NotFinished {
    }

    @Target({ ElementType.METHOD, ElementType.ANNOTATION_TYPE })
    @Retention(RetentionPolicy.RUNTIME)
    @ApiResponse(responseCode = "404", description = "template-not-found",
            content = @Content(mediaType = PROBLEM_JSON,
                    schema = @Schema(implementation = ProblemResponse.class)))
    public @interface TemplateNotFound {
    }

    @Target({ ElementType.METHOD, ElementType.ANNOTATION_TYPE })
    @Retention(RetentionPolicy.RUNTIME)
    @ApiResponse(responseCode = "409", description = "template-name-taken or template-limit-reached",
            content = @Content(mediaType = PROBLEM_JSON,
                    schema = @Schema(implementation = ProblemResponse.class)))
    public @interface TemplateConflict {
    }

    @Target({ ElementType.METHOD, ElementType.ANNOTATION_TYPE })
    @Retention(RetentionPolicy.RUNTIME)
    @ApiResponse(responseCode = "422", description = "idempotency-key-reused",
            content = @Content(mediaType = PROBLEM_JSON,
                    schema = @Schema(implementation = ProblemResponse.class)))
    public @interface Unprocessable {
    }

    @Target({ ElementType.METHOD, ElementType.ANNOTATION_TYPE })
    @Retention(RetentionPolicy.RUNTIME)
    @ApiResponse(responseCode = "503", description = "queue-full; honour Retry-After",
            content = @Content(mediaType = PROBLEM_JSON,
                    schema = @Schema(implementation = ProblemResponse.class)))
    public @interface ServiceUnavailable {
    }

    @Target({ ElementType.METHOD, ElementType.ANNOTATION_TYPE })
    @Retention(RetentionPolicy.RUNTIME)
    @ApiResponse(responseCode = "429", description = "rate-limited; honour Retry-After",
            content = @Content(mediaType = PROBLEM_JSON,
                    schema = @Schema(implementation = ProblemResponse.class)))
    public @interface TooManyRequests {
    }
}
