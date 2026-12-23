package dev.agentrunner.controlplane.template.entity;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import dev.agentrunner.controlplane.run.entity.RunPriority;

public record TaskTemplate(UUID id, String name, String task, RunPriority priority,
        List<String> tags, Instant createdAt) {
    // The row mapper hands over a mutable list.
    public TaskTemplate {
        tags = List.copyOf(tags);
    }
}
