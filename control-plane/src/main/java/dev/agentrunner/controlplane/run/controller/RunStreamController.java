package dev.agentrunner.controlplane.run.controller;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import dev.agentrunner.controlplane.run.service.RunStreamBroadcaster;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;

@RestController
@RequestMapping("/api/v1/runs")
@Tag(name = "client")
public class RunStreamController {

    private final RunStreamBroadcaster broadcaster;

    public RunStreamController(final RunStreamBroadcaster broadcaster) {
        this.broadcaster = broadcaster;
    }

    @GetMapping(path = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @ApiResponse(responseCode = "200", description = "An open event stream",
            content = @Content(mediaType = MediaType.TEXT_EVENT_STREAM_VALUE,
                    schema = @Schema(type = "string")))
    @Operation(summary = "Stream run changes (Server-Sent Events)",
            description = "Event 'run' carries a RunResponse whenever a run row changes; event "
                    + "'run-event' carries a RunEventResponse whenever an event is appended; "
                    + "': keep-alive' comments keep the connection open. Nothing missed while "
                    + "disconnected is replayed: re-fetch the list after reconnecting.")
    public SseEmitter streamRuns() {
        return broadcaster.register();
    }
}
