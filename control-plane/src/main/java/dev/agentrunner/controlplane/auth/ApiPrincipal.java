package dev.agentrunner.controlplane.auth;

public sealed interface ApiPrincipal permits ClientPrincipal, WorkerPrincipal {
}
