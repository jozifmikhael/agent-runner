package dev.agentrunner.controlplane.run.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

// Defaults live only in application.yaml: the @Scheduled sweep interval is read from the same
// property via a placeholder, which can't see a Java-side default, so there is one source either
// way, and application.yaml is it.
@ConfigurationProperties("agent-runner.lease")
public record LeaseProperties(Duration duration, Duration sweepInterval, int maxAttempts) {
}
