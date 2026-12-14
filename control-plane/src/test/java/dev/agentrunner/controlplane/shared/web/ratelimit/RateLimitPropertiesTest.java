package dev.agentrunner.controlplane.shared.web.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import jakarta.validation.Validation;
import jakarta.validation.Validator;

class RateLimitPropertiesTest {

    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    @Test
    void aSubmitPerMinuteOfZeroIsRejectedBecauseItWouldRefuseEverySubmit() {
        assertThat(validator.validate(new RateLimitProperties(0))).hasSize(1);
    }

    @Test
    void aPositiveSubmitPerMinuteIsAccepted() {
        assertThat(validator.validate(new RateLimitProperties(1))).isEmpty();
    }
}
