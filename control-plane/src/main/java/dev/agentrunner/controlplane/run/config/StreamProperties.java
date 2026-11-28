package dev.agentrunner.controlplane.run.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.NotNull;

// Defaults live only in application.yaml, like LeaseProperties. timeout bounds one connection;
// a browser's EventSource reconnects by itself when it ends.
@Validated
@ConfigurationProperties("agent-runner.stream")
public record StreamProperties(@NotNull Duration timeout, @NotNull Duration keepAliveInterval) {
}
