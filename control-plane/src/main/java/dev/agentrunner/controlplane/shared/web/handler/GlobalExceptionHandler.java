package dev.agentrunner.controlplane.shared.web.handler;

import java.util.List;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.method.ParameterErrors;
import org.springframework.validation.method.ParameterValidationResult;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import dev.agentrunner.controlplane.run.exception.IdempotencyKeyConflictException;
import dev.agentrunner.controlplane.run.exception.InvalidCursorException;
import dev.agentrunner.controlplane.run.exception.QueueFullException;
import dev.agentrunner.controlplane.run.exception.RunNotAwaitingApprovalException;
import dev.agentrunner.controlplane.run.exception.RunNotCancellableException;
import dev.agentrunner.controlplane.run.exception.RunNotFoundException;
import dev.agentrunner.controlplane.run.exception.RunNotFinishedException;
import dev.agentrunner.controlplane.run.exception.RunNotHeldException;
import dev.agentrunner.controlplane.shared.web.header.RetryAfter;
import dev.agentrunner.controlplane.shared.web.model.FieldViolation;
import dev.agentrunner.controlplane.shared.web.model.ProblemType;
import dev.agentrunner.controlplane.template.exception.TemplateLimitReachedException;
import dev.agentrunner.controlplane.template.exception.TemplateNameTakenException;
import dev.agentrunner.controlplane.template.exception.TemplateNotFoundException;

@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(RunNotFoundException.class)
    public ProblemDetail handleRunNotFoundException(final RunNotFoundException exception) {
        return problem(HttpStatus.NOT_FOUND, ProblemType.RUN_NOT_FOUND, exception.getMessage());
    }

    @ExceptionHandler(RunNotHeldException.class)
    public ProblemDetail handleRunNotHeldException(final RunNotHeldException exception) {
        return problem(HttpStatus.CONFLICT, ProblemType.RUN_NOT_HELD, exception.getMessage());
    }

    @ExceptionHandler(RunNotAwaitingApprovalException.class)
    public ProblemDetail handleRunNotAwaitingApprovalException(
            final RunNotAwaitingApprovalException exception) {
        return problem(HttpStatus.CONFLICT, ProblemType.RUN_NOT_AWAITING_APPROVAL,
                exception.getMessage());
    }

    @ExceptionHandler(RunNotCancellableException.class)
    public ProblemDetail handleRunNotCancellableException(
            final RunNotCancellableException exception) {
        return problem(HttpStatus.CONFLICT, ProblemType.RUN_NOT_CANCELLABLE,
                exception.getMessage());
    }

    @ExceptionHandler(RunNotFinishedException.class)
    public ProblemDetail handleRunNotFinishedException(
            final RunNotFinishedException exception) {
        return problem(HttpStatus.CONFLICT, ProblemType.RUN_NOT_FINISHED,
                exception.getMessage());
    }

    @ExceptionHandler(TemplateNotFoundException.class)
    public ProblemDetail handleTemplateNotFoundException(
            final TemplateNotFoundException exception) {
        return problem(HttpStatus.NOT_FOUND, ProblemType.TEMPLATE_NOT_FOUND,
                exception.getMessage());
    }

    @ExceptionHandler(TemplateNameTakenException.class)
    public ProblemDetail handleTemplateNameTakenException(
            final TemplateNameTakenException exception) {
        return problem(HttpStatus.CONFLICT, ProblemType.TEMPLATE_NAME_TAKEN,
                exception.getMessage());
    }

    @ExceptionHandler(TemplateLimitReachedException.class)
    public ProblemDetail handleTemplateLimitReachedException(
            final TemplateLimitReachedException exception) {
        return problem(HttpStatus.CONFLICT, ProblemType.TEMPLATE_LIMIT_REACHED,
                exception.getMessage());
    }

    @ExceptionHandler(IdempotencyKeyConflictException.class)
    public ProblemDetail handleIdempotencyKeyConflictException(
            final IdempotencyKeyConflictException exception) {
        return problem(HttpStatus.UNPROCESSABLE_CONTENT, ProblemType.IDEMPOTENCY_KEY_REUSED,
                exception.getMessage());
    }

    @ExceptionHandler(InvalidCursorException.class)
    public ProblemDetail handleInvalidCursorException(final InvalidCursorException exception) {
        var problemDetail = problem(HttpStatus.BAD_REQUEST, ProblemType.VALIDATION_FAILED,
                exception.getMessage());
        problemDetail.setProperty("errors",
                List.of(new FieldViolation("cursor", exception.getMessage())));

        return problemDetail;
    }

    @ExceptionHandler(QueueFullException.class)
    public ResponseEntity<ProblemDetail> handleQueueFullException(
            final QueueFullException exception) {
        var problemDetail = problem(HttpStatus.SERVICE_UNAVAILABLE, ProblemType.QUEUE_FULL,
                exception.getMessage());

        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, RetryAfter.headerValue(exception.retryAfter()))
                .body(problemDetail);
    }

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(
            MethodArgumentNotValidException exception,
            HttpHeaders headers,
            HttpStatusCode status,
            WebRequest request) {
        var problemDetail = ProblemType.VALIDATION_FAILED.applyTo(exception.getBody());
        var fieldErrors = exception.getBindingResult()
                .getFieldErrors()
                .stream()
                .map((fieldError) -> new FieldViolation(fieldError.getField(),
                        fieldError.getDefaultMessage()))
                .toList();
        problemDetail.setProperty("errors", fieldErrors);

        return ResponseEntity.status(status).body(problemDetail);
    }

    @Override
    protected ResponseEntity<Object> handleHandlerMethodValidationException(
            HandlerMethodValidationException exception,
            HttpHeaders headers,
            HttpStatusCode status,
            WebRequest request) {
        var problemDetail = ProblemType.VALIDATION_FAILED.applyTo(exception.getBody());
        var fieldErrors = exception.getParameterValidationResults()
                .stream()
                .flatMap(GlobalExceptionHandler::fieldViolations)
                .toList();
        problemDetail.setProperty("errors", fieldErrors);

        return ResponseEntity.status(status).body(problemDetail);
    }

    // Every other 400 the framework raises (unreadable body, wrong parameter type) is also a
    // request the client must fix, so it shares the validation-failed type. Other statuses keep
    // the default type: they have no slug in the contract.
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(
            Exception exception,
            Object body,
            HttpHeaders headers,
            HttpStatusCode statusCode,
            WebRequest request) {
        if (statusCode.isSameCodeAs(HttpStatus.BAD_REQUEST) && body instanceof ProblemDetail
                problemDetail) {
            ProblemType.VALIDATION_FAILED.applyTo(problemDetail);
        }

        return super.handleExceptionInternal(exception, body, headers, statusCode, request);
    }

    // A validated @RequestBody carries nested field names via ParameterErrors; a validated
    // scalar parameter, like @WorkerId, has none, so the parameter's own name is the field,
    // except a header parameter, which should be named after the header the client sent.
    private static Stream<FieldViolation> fieldViolations(final ParameterValidationResult result) {
        if (result instanceof ParameterErrors parameterErrors) {
            return parameterErrors.getFieldErrors()
                    .stream()
                    .map((fieldError) -> new FieldViolation(fieldError.getField(),
                            fieldError.getDefaultMessage()));
        }

        return result.getResolvableErrors()
                .stream()
                .map((error) -> new FieldViolation(fieldName(result.getMethodParameter()),
                        error.getDefaultMessage()));
    }

    private static String fieldName(final MethodParameter parameter) {
        var requestHeader = parameter.getParameterAnnotation(RequestHeader.class);

        return requestHeader != null && !requestHeader.name().isEmpty()
                ? requestHeader.name()
                : parameter.getParameterName();
    }

    @ExceptionHandler(Exception.class)
    public ProblemDetail handleUnexpected(final Exception exception) {
        log.error("Unhandled exception", exception);

        return problem(HttpStatus.INTERNAL_SERVER_ERROR, ProblemType.INTERNAL_ERROR,
                "An error occurred");
    }

    private static ProblemDetail problem(final HttpStatus status, final ProblemType type,
            final String detail) {
        return type.applyTo(ProblemDetail.forStatusAndDetail(status, detail));
    }
}
