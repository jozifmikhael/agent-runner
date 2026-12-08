package dev.agentrunner.controlplane.run.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import jakarta.validation.Validation;
import jakarta.validation.Validator;

class GatePropertiesTest {

    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    @ParameterizedTest
    @ValueSource(strings = { "1.5", "-0.1", "0.8125" })
    void aMinScoreOutOfRangeOrTooPreciseIsRejected(final String value) {
        assertThat(validator.validate(new GateProperties(new BigDecimal(value)))).hasSize(1);
    }

    @Test
    void aMissingMinScoreIsRejected() {
        assertThat(validator.validate(new GateProperties(null))).hasSize(1);
    }

    @Test
    void aValidMinScoreBindsAndIsAccepted() {
        var source = new MapConfigurationPropertySource(
                Map.of("agent-runner.gate.min-score", "0.8"));

        var bound = new Binder(source).bind("agent-runner.gate", GateProperties.class).get();

        assertThat(bound.minScore()).isEqualByComparingTo("0.8");
        assertThat(validator.validate(bound)).isEmpty();
    }
}
