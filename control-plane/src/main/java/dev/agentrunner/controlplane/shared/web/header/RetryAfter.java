package dev.agentrunner.controlplane.shared.web.header;

import java.time.Duration;

public final class RetryAfter {

    private static final long MIN_SECONDS = 1;

    private RetryAfter() {
    }

    // Whole seconds, rounded up and never 0: "Retry-After: 0" would tell a client to retry at
    // once, which is what the header exists to prevent.
    public static String headerValue(final Duration delay) {
        var seconds = (delay.toMillis() + 999) / 1000;

        return String.valueOf(Math.max(MIN_SECONDS, seconds));
    }
}
