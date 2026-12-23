package dev.agentrunner.controlplane.template.controller;

import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import dev.agentrunner.controlplane.shared.web.model.ProblemResponses;
import dev.agentrunner.controlplane.template.dto.TemplateListResponse;
import dev.agentrunner.controlplane.template.dto.TemplateRequest;
import dev.agentrunner.controlplane.template.dto.TemplateResponse;
import dev.agentrunner.controlplane.template.service.TemplateService;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;

// Under /api/v1/runs because the dashboard proxy and CORS expose only that prefix; the literal
// path wins over RunController's /{runId}.
@RestController
@RequestMapping("/api/v1/runs/templates")
@Tag(name = "client")
public class TemplateController {

    private final TemplateService templateService;

    public TemplateController(final TemplateService templateService) {
        this.templateService = templateService;
    }

    @GetMapping
    @ApiResponse(responseCode = "200", description = "Every template, sorted by name",
            content = @Content(schema = @Schema(implementation = TemplateListResponse.class)))
    public ResponseEntity<TemplateListResponse> listTemplates() {
        return ResponseEntity.ok(TemplateListResponse.from(templateService.list()));
    }

    @PostMapping
    @ApiResponse(responseCode = "201", description = "Template created",
            content = @Content(schema = @Schema(implementation = TemplateResponse.class)))
    @ProblemResponses.BadRequest
    @ProblemResponses.TemplateConflict
    public ResponseEntity<TemplateResponse> createTemplate(
            @RequestBody @Valid TemplateRequest request) {
        var template = templateService.create(request.name(), request.task(), request.priority(),
                request.tags());

        var uri = ServletUriComponentsBuilder.fromCurrentRequest()
                .path("/{id}")
                .buildAndExpand(template.id())
                .toUri();

        return ResponseEntity.created(uri).body(TemplateResponse.from(template));
    }

    @DeleteMapping("/{templateId}")
    @ApiResponse(responseCode = "204", description = "Template deleted", content = @Content)
    @ProblemResponses.BadRequest
    @ProblemResponses.TemplateNotFound
    public ResponseEntity<Void> deleteTemplate(@PathVariable UUID templateId) {
        templateService.delete(templateId);

        return ResponseEntity.noContent().build();
    }
}
