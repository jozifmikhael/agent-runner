package dev.agentrunner.controlplane.run.config;

import java.time.Duration;

import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.NotNull;

// Defaults live only in application.yaml, like LeaseProperties. Validated so a bad value fails
// at startup: a zero offline-after would show every worker offline.
@Validated
@ConfigurationProperties("agent-runner.workers")
public record WorkersProperties(@NotNull @DurationMin(seconds = 1) Duration offlineAfter,
        @NotNull @DurationMin(seconds = 1) Duration statsWindow) {
}
