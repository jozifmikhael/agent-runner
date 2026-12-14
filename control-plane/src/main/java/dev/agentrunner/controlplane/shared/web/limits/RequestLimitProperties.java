package dev.agentrunner.controlplane.shared.web.limits;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;

// The default lives only in application.yaml. Validated so a bad value fails at startup: a
// limit of 0 would refuse every request that has a body.
@Validated
@ConfigurationProperties("agent-runner.limits")
public record RequestLimitProperties(@NotNull DataSize maxRequestBytes) {

    // A null is reported by @NotNull, not by a NullPointerException here.
    @AssertTrue(message = "must be positive")
    public boolean isMaxRequestBytesPositive() {
        return maxRequestBytes == null || maxRequestBytes.toBytes() > 0;
    }
}
