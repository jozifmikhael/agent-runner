package dev.agentrunner.controlplane.template.exception;

public class TemplateNameTakenException extends RuntimeException {

    public TemplateNameTakenException() {
        super("A template with this name already exists");
    }
}
