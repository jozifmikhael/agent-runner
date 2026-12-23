package dev.agentrunner.controlplane.template.service;

import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;

import dev.agentrunner.controlplane.run.entity.RunPriority;
import dev.agentrunner.controlplane.template.entity.TaskTemplate;
import dev.agentrunner.controlplane.template.exception.TemplateLimitReachedException;
import dev.agentrunner.controlplane.template.exception.TemplateNameTakenException;
import dev.agentrunner.controlplane.template.exception.TemplateNotFoundException;
import dev.agentrunner.controlplane.template.repository.TemplateRepository;

@Service
public class TemplateService {

    // Keeps the unpaged list bounded.
    private static final int MAX_TEMPLATES = 200;

    private final TemplateRepository repository;

    public TemplateService(final TemplateRepository repository) {
        this.repository = repository;
    }

    public List<TaskTemplate> list() {
        return repository.findAll();
    }

    // The count and the insert are separate statements, so concurrent creates can overshoot the
    // limit by the number in flight; it only has to keep the list small.
    public TaskTemplate create(final String name, final String task, final RunPriority priority,
            final List<String> tags) {
        if (repository.count() >= MAX_TEMPLATES) {
            throw new TemplateLimitReachedException(MAX_TEMPLATES);
        }

        return repository.insertIfAbsent(name, task, priority, tags)
                .orElseThrow(TemplateNameTakenException::new);
    }

    public void delete(final UUID templateId) {
        if (repository.deleteById(templateId) == 0) {
            throw new TemplateNotFoundException(templateId);
        }
    }
}
