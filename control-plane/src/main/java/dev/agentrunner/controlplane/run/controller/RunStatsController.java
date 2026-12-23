package dev.agentrunner.controlplane.run.controller;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import dev.agentrunner.controlplane.run.dto.RunStatsResponse;
import dev.agentrunner.controlplane.run.service.RunStatsService;
import dev.agentrunner.controlplane.shared.web.model.ProblemResponses;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

// The literal path wins over RunController's /{runId}.
@RestController
@RequestMapping("/api/v1/runs")
@Tag(name = "client")
public class RunStatsController {

    private static final String DEFAULT_HOURS = "24";
    private static final int MAX_HOURS = 168;

    private final RunStatsService runStatsService;

    public RunStatsController(final RunStatsService runStatsService) {
        this.runStatsService = runStatsService;
    }

    @GetMapping("/stats")
    @ApiResponse(responseCode = "200", description = "Queue, hourly counts, stage times and tokens",
            content = @Content(schema = @Schema(implementation = RunStatsResponse.class)))
    @ProblemResponses.BadRequest
    @Operation(summary = "Run statistics",
            description = "Covers the current hour and the hours before it, in UTC. A stage is "
                    + "timed only when its start was recorded in the same attempt.")
    public ResponseEntity<RunStatsResponse> getStats(
            @RequestParam(defaultValue = DEFAULT_HOURS) @Min(1) @Max(MAX_HOURS) int hours) {
        return ResponseEntity.ok(RunStatsResponse.from(runStatsService.stats(hours)));
    }
}
