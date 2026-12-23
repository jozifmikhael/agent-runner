package dev.agentrunner.controlplane.run.dto;

import java.util.List;

import org.hibernate.validator.constraints.UniqueElements;

import dev.agentrunner.controlplane.run.entity.RunPriority;
import dev.agentrunner.controlplane.run.validation.PostgresText;
import dev.agentrunner.controlplane.run.validation.TaskTag;
import dev.agentrunner.controlplane.run.validation.TextLimits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

// An explicit JSON null for priority or tags is the same as leaving it out. The tags list is
// neither copied nor inspected here, so a null entry reaches validation as tags[<i>].
public record RunRequest(
    @NotBlank(message = "Task cannot be blank")
    @Size(max = TextLimits.MAX_TASK_LENGTH)
    @PostgresText
    String task,
    RunPriority priority,
    @Size(max = TextLimits.MAX_TAGS)
    @UniqueElements
    List<@NotNull @TaskTag String> tags
){
    public RunRequest {
        if (priority == null) {
            priority = RunPriority.NORMAL;
        }
        if (tags == null) {
            tags = List.of();
        }
    }
}
