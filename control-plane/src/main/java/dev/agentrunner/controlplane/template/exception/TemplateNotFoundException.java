package dev.agentrunner.controlplane.template.exception;

import java.util.UUID;

public class TemplateNotFoundException extends RuntimeException {

    public TemplateNotFoundException(final UUID id) {
        super("Template with id: %s does not exist".formatted(id));
    }
}
