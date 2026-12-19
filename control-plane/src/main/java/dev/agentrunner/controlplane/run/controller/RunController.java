package dev.agentrunner.controlplane.run.controller;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import dev.agentrunner.controlplane.auth.ClientPrincipal;
import dev.agentrunner.controlplane.run.dto.RunDecisionRequest;
import dev.agentrunner.controlplane.run.dto.RunDetailResponse;
import dev.agentrunner.controlplane.run.dto.RunPageResponse;
import dev.agentrunner.controlplane.run.dto.RunRequest;
import dev.agentrunner.controlplane.run.dto.RunResponse;
import dev.agentrunner.controlplane.run.entity.RunCursor;
import dev.agentrunner.controlplane.run.entity.RunStatus;
import dev.agentrunner.controlplane.run.service.RunService;
import dev.agentrunner.controlplane.run.validation.IdempotencyKey;
import dev.agentrunner.controlplane.run.validation.PostgresText;
import dev.agentrunner.controlplane.run.validation.TaskTag;
import dev.agentrunner.controlplane.run.validation.TextLimits;
import dev.agentrunner.controlplane.shared.web.model.ProblemResponses;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

@RestController
@RequestMapping("/api/v1/runs")
@Tag(name = "client")
public class RunController {

    private static final String DEFAULT_LIMIT = "20";
    private static final int MAX_LIMIT = 100;

    private final RunService runService;

    public RunController(final RunService runService) {
        this.runService = runService;
    }

    @PostMapping
    @ApiResponse(responseCode = "201", description = "Run created",
            content = @Content(schema = @Schema(implementation = RunResponse.class)))
    @ApiResponse(responseCode = "200",
            description = "The Idempotency-Key was already used for this request; the existing run",
            content = @Content(schema = @Schema(implementation = RunResponse.class)))
    @ProblemResponses.BadRequest
    @ProblemResponses.Unprocessable
    @ProblemResponses.TooManyRequests
    @ProblemResponses.ServiceUnavailable
    public ResponseEntity<RunResponse> createRun(@RequestBody @Valid RunRequest request,
            @RequestHeader(name = "Idempotency-Key", required = false) @IdempotencyKey
            String idempotencyKey) {
        var submission = runService.createRun(request.task(), request.priority(), request.tags(),
                idempotencyKey);

        var uri = ServletUriComponentsBuilder.fromCurrentRequest()
                .path("/{id}")
                .buildAndExpand(submission.run().id())
                .toUri();
        var status = submission.created() ? HttpStatus.CREATED : HttpStatus.OK;

        return ResponseEntity.status(status).location(uri).body(RunResponse.from(submission.run()));
    }

    @GetMapping
    @ApiResponse(responseCode = "200", description = "One page, newest first",
            content = @Content(schema = @Schema(implementation = RunPageResponse.class)))
    @ProblemResponses.BadRequest
    public ResponseEntity<RunPageResponse> listRuns(
            @RequestParam(required = false) RunStatus status,
            @RequestParam(required = false) @TaskTag String tag,
            @RequestParam(required = false)
            @Size(min = 1, max = TextLimits.MAX_SEARCH_LENGTH) @PostgresText String q,
            @RequestParam(defaultValue = DEFAULT_LIMIT) @Min(1) @Max(MAX_LIMIT) int limit,
            @RequestParam(required = false) String cursor) {
        var decodedCursor = cursor == null ? null : RunCursor.decode(cursor);
        var page = runService.listRuns(status, tag, q, limit, decodedCursor);

        return ResponseEntity.ok(RunPageResponse.from(page));
    }

    @GetMapping("/{runId}")
    @ApiResponse(responseCode = "200", description = "The run with its event history",
            content = @Content(schema = @Schema(implementation = RunDetailResponse.class)))
    @ProblemResponses.BadRequest
    @ProblemResponses.NotFound
    public ResponseEntity<RunDetailResponse> getRun(@PathVariable UUID runId) {
        var runWithEvents = runService.getRunWithEvents(runId);

        return ResponseEntity.ok(RunDetailResponse.from(runWithEvents));
    }

    @PostMapping("/{runId}/decision")
    @ApiResponse(responseCode = "200", description = "The run, succeeded or failed",
            content = @Content(schema = @Schema(implementation = RunResponse.class)))
    @ProblemResponses.BadRequest
    @ProblemResponses.NotFound
    @ProblemResponses.NotAwaitingApproval
    public ResponseEntity<RunResponse> decideRun(@PathVariable UUID runId,
            @RequestBody @Valid RunDecisionRequest request) {
        var run = runService.decide(runId, request.decision(), request.reviewer(),
                request.comment());

        return ResponseEntity.ok(RunResponse.from(run));
    }

    @PostMapping("/{runId}/retry")
    @ApiResponse(responseCode = "201", description = "Run created",
            content = @Content(schema = @Schema(implementation = RunResponse.class)))
    @ApiResponse(responseCode = "200",
            description = "The Idempotency-Key was already used for this request; the existing run",
            content = @Content(schema = @Schema(implementation = RunResponse.class)))
    @ProblemResponses.BadRequest
    @ProblemResponses.NotFound
    @ProblemResponses.NotFinished
    @ProblemResponses.Unprocessable
    @ProblemResponses.TooManyRequests
    @ProblemResponses.ServiceUnavailable
    public ResponseEntity<RunResponse> retryRun(@PathVariable UUID runId,
            @RequestHeader(name = "Idempotency-Key", required = false) @IdempotencyKey
            String idempotencyKey) {
        var submission = runService.retry(runId, idempotencyKey);

        // Not fromCurrentRequest(): that would append the id to .../retry.
        var uri = ServletUriComponentsBuilder.fromCurrentContextPath()
                .path("/api/v1/runs/{id}")
                .buildAndExpand(submission.run().id())
                .toUri();
        var status = submission.created() ? HttpStatus.CREATED : HttpStatus.OK;

        return ResponseEntity.status(status).location(uri).body(RunResponse.from(submission.run()));
    }

    @PostMapping("/{runId}/cancel")
    @ApiResponse(responseCode = "200", description = "The run, cancelled",
            content = @Content(schema = @Schema(implementation = RunResponse.class)))
    @ProblemResponses.BadRequest
    @ProblemResponses.NotFound
    @ProblemResponses.NotCancellable
    public ResponseEntity<RunResponse> cancelRun(@PathVariable UUID runId,
            @AuthenticationPrincipal ClientPrincipal principal) {
        var run = runService.cancel(runId, principal.name());

        return ResponseEntity.ok(RunResponse.from(run));
    }

}
