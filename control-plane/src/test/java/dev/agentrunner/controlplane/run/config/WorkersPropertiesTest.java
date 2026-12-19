package dev.agentrunner.controlplane.run.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import jakarta.validation.Validation;
import jakarta.validation.Validator;

class WorkersPropertiesTest {

    private static final Duration OFFLINE_AFTER = Duration.ofSeconds(75);
    private static final Duration STATS_WINDOW = Duration.ofHours(24);

    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    @Test
    void aZeroOfflineAfterIsRejected() {
        var violations = validator.validate(new WorkersProperties(Duration.ZERO, STATS_WINDOW));

        assertThat(violations).hasSize(1);
        assertThat(violations.iterator().next().getPropertyPath()).hasToString("offlineAfter");
    }

    @Test
    void aZeroStatsWindowIsRejected() {
        var violations = validator.validate(new WorkersProperties(OFFLINE_AFTER, Duration.ZERO));

        assertThat(violations).hasSize(1);
        assertThat(violations.iterator().next().getPropertyPath()).hasToString("statsWindow");
    }

    @Test
    void aMissingOfflineAfterIsRejected() {
        var violations = validator.validate(new WorkersProperties(null, STATS_WINDOW));

        assertThat(violations).hasSize(1);
        assertThat(violations.iterator().next().getPropertyPath()).hasToString("offlineAfter");
    }

    @Test
    void aMissingStatsWindowIsRejected() {
        var violations = validator.validate(new WorkersProperties(OFFLINE_AFTER, null));

        assertThat(violations).hasSize(1);
        assertThat(violations.iterator().next().getPropertyPath()).hasToString("statsWindow");
    }

    @Test
    void positiveDurationsAreAccepted() {
        assertThat(validator.validate(new WorkersProperties(Duration.ofSeconds(1),
                Duration.ofSeconds(1)))).isEmpty();
    }
}
