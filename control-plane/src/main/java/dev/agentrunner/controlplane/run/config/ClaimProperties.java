package dev.agentrunner.controlplane.run.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

// Defaults live only in application.yaml, like LeaseProperties.
@ConfigurationProperties("agent-runner.claim")
public record ClaimProperties(Duration retryAfter, Duration listenerHealthInterval) {
}
