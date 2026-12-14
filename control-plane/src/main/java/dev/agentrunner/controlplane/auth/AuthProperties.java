package dev.agentrunner.controlplane.auth;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import dev.agentrunner.controlplane.run.validation.Reviewer;
import dev.agentrunner.controlplane.run.validation.WorkerId;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

// Defaults live only in application.yaml, like LeaseProperties. sha256 is deliberately not
// validated here: Boot's bind-failure report prints the rejected value, so a person who pasted
// the key instead of its hash would get the key in the log. ApiKeyRegistry checks it by property
// path and never echoes it.
@Validated
@ConfigurationProperties("agent-runner.auth")
public record AuthProperties(
        @NotNull List<@Valid ClientKey> clients,
        @NotNull List<@Valid WorkerKey> workers) {

    public record ClientKey(@NotNull @Reviewer String name, String sha256) {
    }

    public record WorkerKey(@NotNull @WorkerId String workerId, String sha256) {
    }
}
