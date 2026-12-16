package dev.agentrunner.controlplane.auth;

public record WorkerPrincipal(String workerId) implements ApiPrincipal {
}
