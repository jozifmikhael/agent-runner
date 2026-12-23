package dev.agentrunner.controlplane.run.validation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class PostgresTextValidatorTest {

    private final PostgresTextValidator validator = new PostgresTextValidator();

    @ParameterizedTest
    @ValueSource(strings = { "", "plain", "\uD83D\uDE00", "a\uD83D\uDE00b", "\uD7FF",
            "\uE000", "\uFFFD" })
    void acceptsTextPostgresStoresExactly(final String value) {
        assertThat(validator.isValid(value, null)).isTrue();
    }

    @Test
    void acceptsNull() {
        assertThat(validator.isValid(null, null)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = { "a\u0000b", "a\uD800b", "\uD800", "\uDE00", "\uDFFF",
            "\uDE00\uD83D", "\uD83D\uD83D\uDE00" })
    void refusesTextPostgresCannotStoreExactly(final String value) {
        assertThat(validator.isValid(value, null)).isFalse();
    }
}
