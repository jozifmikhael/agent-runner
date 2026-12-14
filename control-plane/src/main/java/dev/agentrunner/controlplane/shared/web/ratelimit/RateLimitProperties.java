package dev.agentrunner.controlplane.shared.web.ratelimit;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.Positive;

// The default lives only in application.yaml, like QueueProperties. Validated so a bad value
// fails at startup: a limit of 0 would refuse every submit.
@Validated
@ConfigurationProperties("agent-runner.rate-limit")
public record RateLimitProperties(@Positive int submitPerMinute) {
}
