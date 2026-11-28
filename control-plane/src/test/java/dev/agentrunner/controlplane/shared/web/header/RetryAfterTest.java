package dev.agentrunner.controlplane.shared.web.header;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;

class RetryAfterTest {

    @Test
    void wholeSecondsAreSentAsIs() {
        assertThat(RetryAfter.headerValue(Duration.ofSeconds(2))).isEqualTo("2");
    }

    @Test
    void aSubSecondDelayIsRoundedUpToOneSecondNotZero() {
        assertThat(RetryAfter.headerValue(Duration.ofMillis(500))).isEqualTo("1");
    }

    @Test
    void aFractionalDelayIsRoundedUp() {
        assertThat(RetryAfter.headerValue(Duration.ofMillis(1500))).isEqualTo("2");
    }
}
