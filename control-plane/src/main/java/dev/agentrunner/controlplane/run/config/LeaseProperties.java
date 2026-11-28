package dev.agentrunner.controlplane.run.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("agent-runner.lease")
public record LeaseProperties(
        @DefaultValue("30s") Duration duration,
        @DefaultValue("5s") Duration sweepInterval,
        @DefaultValue("3") int maxAttempts) {
}
