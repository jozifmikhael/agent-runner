package dev.agentrunner.controlplane.shared.web.handler;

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
import dev.agentrunner.controlplane.run.exception.QueueFullException;
import dev.agentrunner.controlplane.run.exception.RunNotFoundException;
import dev.agentrunner.controlplane.run.exception.RunNotHeldException;
import dev.agentrunner.controlplane.shared.web.header.RetryAfter;
import dev.agentrunner.controlplane.shared.web.model.FieldViolation;

@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(RunNotFoundException.class)
    public ProblemDetail handleRunNotFoundException(final RunNotFoundException exception) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, exception.getMessage());
    }

    @ExceptionHandler(RunNotHeldException.class)
    public ProblemDetail handleRunNotHeldException(final RunNotHeldException exception) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, exception.getMessage());
    }

    @ExceptionHandler(IdempotencyKeyConflictException.class)
    public ProblemDetail handleIdempotencyKeyConflictException(
            final IdempotencyKeyConflictException exception) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_CONTENT,
                exception.getMessage());
    }

    @ExceptionHandler(QueueFullException.class)
    public ResponseEntity<ProblemDetail> handleQueueFullException(
            final QueueFullException exception) {
        var problemDetail = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,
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
        var problemDetail = exception.getBody();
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
        var problemDetail = exception.getBody();
        var fieldErrors = exception.getParameterValidationResults()
                .stream()
                .flatMap(GlobalExceptionHandler::fieldViolations)
                .toList();
        problemDetail.setProperty("errors", fieldErrors);

        return ResponseEntity.status(status).body(problemDetail);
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

        return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR,
                "An error occurred");
    }
}
