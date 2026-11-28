package dev.agentrunner.controlplane.shared.web.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import jakarta.validation.Validation;

class CorsPropertiesTest {

    @Test
    void anExplicitOriginIsAccepted() {
        assertThat(violationsFor("http://localhost:5173")).isEmpty();
    }

    @Test
    void aWildcardOriginIsRejected() {
        assertThat(violationsFor("*")).isNotEmpty();
    }

    @Test
    void aWildcardSubdomainOriginIsRejected() {
        assertThat(violationsFor("https://*.example.com")).isNotEmpty();
    }

    private static Set<?> violationsFor(final String origin) {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            return factory.getValidator().validate(new CorsProperties(List.of(origin)));
        }
    }
}
