package dev.agentrunner.controlplane.run.controller;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import dev.agentrunner.controlplane.run.dto.WorkerListResponse;
import dev.agentrunner.controlplane.run.service.WorkerStatusService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;

// Under /api/v1/runs, not /api/v1/workers: the dashboard proxy and CORS expose only the former,
// and the literal path wins over RunController's /{runId}.
@RestController
@RequestMapping("/api/v1/runs")
@Tag(name = "client")
public class WorkerListController {

    private final WorkerStatusService workerStatusService;

    public WorkerListController(final WorkerStatusService workerStatusService) {
        this.workerStatusService = workerStatusService;
    }

    @GetMapping("/workers")
    @ApiResponse(responseCode = "200", description = "Every known worker, sorted by id",
            content = @Content(schema = @Schema(implementation = WorkerListResponse.class)))
    @Operation(summary = "List workers with presence",
            description = "A worker is offline when it has not called the control plane for the "
                    + "configured offline-after time. Counts cover the last statsWindowSeconds.")
    public ResponseEntity<WorkerListResponse> listWorkers() {
        return ResponseEntity.ok(WorkerListResponse.from(workerStatusService.list()));
    }
}
