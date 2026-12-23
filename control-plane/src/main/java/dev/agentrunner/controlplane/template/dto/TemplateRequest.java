package dev.agentrunner.controlplane.template.dto;

import java.util.List;

import org.hibernate.validator.constraints.UniqueElements;

import dev.agentrunner.controlplane.run.entity.RunPriority;
import dev.agentrunner.controlplane.run.validation.PostgresText;
import dev.agentrunner.controlplane.run.validation.TaskTag;
import dev.agentrunner.controlplane.run.validation.TextLimits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

// The task, priority and tags follow RunRequest, so every stored template can be submitted.
public record TemplateRequest(
        @NotBlank @Size(max = TextLimits.MAX_TEMPLATE_NAME_LENGTH) @PostgresText String name,
        @NotBlank(message = "Task cannot be blank")
        @Size(max = TextLimits.MAX_TASK_LENGTH)
        @PostgresText
        String task,
        RunPriority priority,
        @Size(max = TextLimits.MAX_TAGS) @UniqueElements List<@NotNull @TaskTag String> tags) {
    public TemplateRequest {
        if (priority == null) {
            priority = RunPriority.NORMAL;
        }
        if (tags == null) {
            tags = List.of();
        }
    }
}
