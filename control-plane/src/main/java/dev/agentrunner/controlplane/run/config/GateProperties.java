package dev.agentrunner.controlplane.run.config;

import java.math.BigDecimal;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;

// Defaults live only in application.yaml, like LeaseProperties. Three fraction digits is the
// scale the score is stored and compared at, so a finer minimum could never be met exactly.
@Validated
@ConfigurationProperties("agent-runner.gate")
public record GateProperties(
        @NotNull @DecimalMin("0.0") @DecimalMax("1.0") @Digits(integer = 1,
                fraction = 3) BigDecimal minScore) {
}
