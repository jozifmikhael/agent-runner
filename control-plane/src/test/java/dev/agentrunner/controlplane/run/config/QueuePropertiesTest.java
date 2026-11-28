package dev.agentrunner.controlplane.run.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import jakarta.validation.Validation;
import jakarta.validation.Validator;

class QueuePropertiesTest {

    private static final Duration RETRY_AFTER = Duration.ofSeconds(5);

    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    @Test
    void aMaxDepthOfZeroIsRejectedBecauseItWouldRefuseEverySubmit() {
        assertThat(validator.validate(new QueueProperties(0, RETRY_AFTER))).hasSize(1);
    }

    @Test
    void aPositiveMaxDepthIsAccepted() {
        assertThat(validator.validate(new QueueProperties(1, RETRY_AFTER))).isEmpty();
    }
}
