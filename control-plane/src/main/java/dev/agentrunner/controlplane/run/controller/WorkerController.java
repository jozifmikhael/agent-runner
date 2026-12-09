package dev.agentrunner.controlplane.run.controller;

import java.time.Duration;
import java.util.UUID;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import dev.agentrunner.controlplane.run.config.ClaimProperties;
import dev.agentrunner.controlplane.run.dto.HeartbeatRequest;
import dev.agentrunner.controlplane.run.dto.HeartbeatResponse;
import dev.agentrunner.controlplane.run.dto.RunCompletionRequest;
import dev.agentrunner.controlplane.run.dto.RunEventRequest;
import dev.agentrunner.controlplane.run.dto.RunEventResponse;
import dev.agentrunner.controlplane.run.dto.RunResponse;
import dev.agentrunner.controlplane.run.service.RunService;
import dev.agentrunner.controlplane.run.validation.WorkerId;
import dev.agentrunner.controlplane.shared.web.header.RetryAfter;
import dev.agentrunner.controlplane.shared.web.model.ProblemResponses;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

@RestController
@RequestMapping("/api/v1/workers")
@Tag(name = "worker")
public class WorkerController {

    private static final int MAX_WAIT_SECONDS = 30;

    private final RunService runService;
    private final ClaimProperties claimProperties;

    public WorkerController(final RunService runService, final ClaimProperties claimProperties) {
        this.runService = runService;
        this.claimProperties = claimProperties;
    }

    @PostMapping("/{workerId}/claims")
    @ApiResponse(responseCode = "200", description = "A run was claimed",
            content = @Content(schema = @Schema(implementation = RunResponse.class)))
    @ApiResponse(responseCode = "204", description = "No run was queued")
    @ProblemResponses.BadRequest
    public ResponseEntity<RunResponse> claimNext(
            @PathVariable @WorkerId String workerId,
            @RequestParam(defaultValue = "0") @Min(0) @Max(MAX_WAIT_SECONDS) int waitSeconds) {
        return runService.claimNext(workerId, Duration.ofSeconds(waitSeconds))
                .map((run) -> ResponseEntity.ok(RunResponse.from(run)))
                .orElseGet(() -> noRunAvailable(waitSeconds));
    }

    // A long poll already waited, so the worker may ask again at once; only a short poll that
    // came back empty needs telling to back off.
    private ResponseEntity<RunResponse> noRunAvailable(final int waitSeconds) {
        var response = ResponseEntity.noContent();
        if (waitSeconds == 0) {
            response.header(HttpHeaders.RETRY_AFTER,
                    RetryAfter.headerValue(claimProperties.retryAfter()));
        }

        return response.build();
    }

    @PostMapping("/{workerId}/runs/{runId}/events")
    @ApiResponse(responseCode = "201", description = "Event recorded",
            content = @Content(schema = @Schema(implementation = RunEventResponse.class)))
    @ProblemResponses.BadRequest
    @ProblemResponses.NotFound
    @ProblemResponses.Conflict
    public ResponseEntity<RunEventResponse> recordEvent(
            @PathVariable @WorkerId String workerId,
            @PathVariable UUID runId,
            @RequestBody @Valid RunEventRequest request) {
        var event = runService.recordEvent(runId, workerId, request.attempt(),
                request.toNewEvent());

        return ResponseEntity.status(HttpStatus.CREATED).body(RunEventResponse.from(event));
    }

    @PostMapping("/{workerId}/runs/{runId}/completion")
    @ApiResponse(responseCode = "200", description = "The run in its resulting status: `succeeded`, `failed` or `awaiting_approval`.",
            content = @Content(schema = @Schema(implementation = RunResponse.class)))
    @ProblemResponses.BadRequest
    @ProblemResponses.NotFound
    @ProblemResponses.Conflict
    public ResponseEntity<RunResponse> completeRun(
            @PathVariable @WorkerId String workerId,
            @PathVariable UUID runId,
            @RequestBody @Valid RunCompletionRequest request) {
        var evaluation = request.evaluation() == null ? null : request.evaluation().toEvaluation();
        var run = runService.complete(runId, workerId, request.attempt(), request.status(),
                request.message(), request.result(), evaluation);

        return ResponseEntity.ok(RunResponse.from(run));
    }

    @PostMapping("/{workerId}/runs/{runId}/heartbeat")
    @ApiResponse(responseCode = "200", description = "The renewed lease",
            content = @Content(schema = @Schema(implementation = HeartbeatResponse.class)))
    @ProblemResponses.BadRequest
    @ProblemResponses.NotFound
    @ProblemResponses.Conflict
    public ResponseEntity<HeartbeatResponse> heartbeat(
            @PathVariable @WorkerId String workerId,
            @PathVariable UUID runId,
            @RequestBody @Valid HeartbeatRequest request) {
        var run = runService.heartbeat(runId, workerId, request.attempt());

        return ResponseEntity.ok(HeartbeatResponse.from(run));
    }

}
