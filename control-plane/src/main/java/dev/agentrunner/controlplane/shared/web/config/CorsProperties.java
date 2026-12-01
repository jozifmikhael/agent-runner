package dev.agentrunner.controlplane.shared.web.config;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

// Defaults live only in application.yaml, like LeaseProperties. The pattern keeps the list
// explicit: a wildcard origin would let any site call the API from a browser.
@Validated
@ConfigurationProperties("agent-runner.cors")
public record CorsProperties(
        @NotNull List<@Pattern(regexp = "https?://[^*\\s]+") String> allowedOrigins) {
}
