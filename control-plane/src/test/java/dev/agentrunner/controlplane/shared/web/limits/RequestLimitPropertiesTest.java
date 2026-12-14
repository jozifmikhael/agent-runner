package dev.agentrunner.controlplane.shared.web.limits;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

import jakarta.validation.Validation;
import jakarta.validation.Validator;

class RequestLimitPropertiesTest {

    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    @Test
    void aZeroMaxRequestSizeIsRejected() {
        assertThat(validator.validate(new RequestLimitProperties(DataSize.ofBytes(0))))
                .hasSize(1);
    }

    @Test
    void aMissingMaxRequestSizeIsRejected() {
        assertThat(validator.validate(new RequestLimitProperties(null))).hasSize(1);
    }

    @Test
    void aPositiveMaxRequestSizeIsAccepted() {
        assertThat(validator.validate(new RequestLimitProperties(DataSize.ofBytes(1)))).isEmpty();
    }
}
