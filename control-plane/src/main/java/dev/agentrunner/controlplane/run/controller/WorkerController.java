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
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

@RestController
@RequestMapping("/api/v1/workers")
public class WorkerController {

    private static final int MAX_WAIT_SECONDS = 30;

    private final RunService runService;
    private final ClaimProperties claimProperties;

    public WorkerController(final RunService runService, final ClaimProperties claimProperties) {
        this.runService = runService;
        this.claimProperties = claimProperties;
    }

    @PostMapping("/{workerId}/claims")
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
    public ResponseEntity<RunEventResponse> recordEvent(
            @PathVariable @WorkerId String workerId,
            @PathVariable UUID runId,
            @RequestBody @Valid RunEventRequest request) {
        var event = runService.recordEvent(runId, workerId, request.attempt(), request.stage(),
                request.message());

        return ResponseEntity.status(HttpStatus.CREATED).body(RunEventResponse.from(event));
    }

    @PostMapping("/{workerId}/runs/{runId}/completion")
    public ResponseEntity<RunResponse> completeRun(
            @PathVariable @WorkerId String workerId,
            @PathVariable UUID runId,
            @RequestBody @Valid RunCompletionRequest request) {
        var run = runService.complete(runId, workerId, request.attempt(), request.status());

        return ResponseEntity.ok(RunResponse.from(run));
    }

    @PostMapping("/{workerId}/runs/{runId}/heartbeat")
    public ResponseEntity<HeartbeatResponse> heartbeat(
            @PathVariable @WorkerId String workerId,
            @PathVariable UUID runId,
            @RequestBody @Valid HeartbeatRequest request) {
        var run = runService.heartbeat(runId, workerId, request.attempt());

        return ResponseEntity.ok(HeartbeatResponse.from(run));
    }

}
