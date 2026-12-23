package dev.agentrunner.controlplane.template.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import dev.agentrunner.controlplane.run.entity.RunPriority;
import dev.agentrunner.controlplane.template.entity.TaskTemplate;

public record TemplateResponse(UUID id, String name, String task, RunPriority priority,
        List<String> tags, Instant createdAt) {
    public static TemplateResponse from(final TaskTemplate template) {
        return new TemplateResponse(template.id(), template.name(), template.task(),
                template.priority(), template.tags(), template.createdAt());
    }
}
