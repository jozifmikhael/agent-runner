package dev.agentrunner.controlplane.template.dto;

import java.util.List;

import dev.agentrunner.controlplane.template.entity.TaskTemplate;

public record TemplateListResponse(List<TemplateResponse> templates) {
    public static TemplateListResponse from(final List<TaskTemplate> templates) {
        return new TemplateListResponse(templates.stream()
                .map(TemplateResponse::from)
                .toList());
    }
}
