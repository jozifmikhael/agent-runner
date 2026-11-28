package dev.agentrunner.controlplane.run.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

// Defaults live only in application.yaml, like LeaseProperties. Validated so a bad value fails
// at startup: a max depth of 0 would reject every submit.
@Validated
@ConfigurationProperties("agent-runner.queue")
public record QueueProperties(@Positive int maxDepth, @NotNull Duration retryAfter) {
}
