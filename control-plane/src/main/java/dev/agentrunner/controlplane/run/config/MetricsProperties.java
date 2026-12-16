package dev.agentrunner.controlplane.run.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.NotNull;

// Defaults live only in application.yaml, like LeaseProperties.
@Validated
@ConfigurationProperties("agent-runner.metrics")
public record MetricsProperties(@NotNull Duration gaugeRefreshInterval) {
}
