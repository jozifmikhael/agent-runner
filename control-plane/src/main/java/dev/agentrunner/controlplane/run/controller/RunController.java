package dev.agentrunner.controlplane.run.controller;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import dev.agentrunner.controlplane.run.dto.RunDetailResponse;
import dev.agentrunner.controlplane.run.dto.RunRequest;
import dev.agentrunner.controlplane.run.dto.RunResponse;
import dev.agentrunner.controlplane.run.service.RunService;
import dev.agentrunner.controlplane.run.validation.IdempotencyKey;
import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/v1/runs")
public class RunController {

    private final RunService runService;

    public RunController(final RunService runService) {
        this.runService = runService;
    }

    @PostMapping
    public ResponseEntity<RunResponse> createRun(@RequestBody @Valid RunRequest request,
            @RequestHeader(name = "Idempotency-Key", required = false) @IdempotencyKey
            String idempotencyKey) {
        var submission = runService.createRun(request.task(), idempotencyKey);

        var uri = ServletUriComponentsBuilder.fromCurrentRequest()
                .path("/{id}")
                .buildAndExpand(submission.run().id())
                .toUri();
        var status = submission.created() ? HttpStatus.CREATED : HttpStatus.OK;

        return ResponseEntity.status(status).location(uri).body(RunResponse.from(submission.run()));
    }

    @GetMapping("/{runId}")
    public ResponseEntity<RunDetailResponse> getRun(@PathVariable UUID runId) {
        var runWithEvents = runService.getRunWithEvents(runId);

        return ResponseEntity.ok(RunDetailResponse.from(runWithEvents));
    }

}
