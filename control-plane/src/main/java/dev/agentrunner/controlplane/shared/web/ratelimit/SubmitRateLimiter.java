package dev.agentrunner.controlplane.shared.web.ratelimit;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

// One token bucket per client name, in memory: each control plane instance counts on its own, and
// a restart refills every bucket. Keys are configured client names only, so the map is bounded.
@Component
public class SubmitRateLimiter {

    private static final long REFILL_WINDOW_NANOS = Duration.ofMinutes(1).toNanos();

    private final int capacity;
    private final double nanosPerToken;
    private final LongSupplier nanoClock;
    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();

    @Autowired
    public SubmitRateLimiter(final RateLimitProperties properties) {
        this(properties, System::nanoTime);
    }

    // The clock is monotonic, so a wall-clock jump cannot mint tokens.
    SubmitRateLimiter(final RateLimitProperties properties, final LongSupplier nanoClock) {
        this.capacity = properties.submitPerMinute();
        this.nanosPerToken = (double) REFILL_WINDOW_NANOS / capacity;
        this.nanoClock = nanoClock;
    }

    // Empty when a token was taken; otherwise how long until one is available.
    public Optional<Duration> tryAcquire(final String client) {
        return buckets.computeIfAbsent(client, (name) -> new Bucket(capacity)).tryTake();
    }

    private final class Bucket {

        private double tokens;
        private long lastRefillNanos;

        Bucket(final int capacity) {
            this.tokens = capacity;
            this.lastRefillNanos = nanoClock.getAsLong();
        }

        // Synchronized, with the clock read inside, so two threads cannot refill from
        // out-of-order timestamps or both take the last token.
        synchronized Optional<Duration> tryTake() {
            var now = nanoClock.getAsLong();
            var elapsed = Math.max(0, now - lastRefillNanos);
            tokens = Math.min(capacity, tokens + elapsed / nanosPerToken);
            lastRefillNanos = Math.max(lastRefillNanos, now);
            if (tokens >= 1) {
                tokens -= 1;

                return Optional.empty();
            }

            return Optional.of(Duration.ofNanos((long) Math.ceil((1 - tokens) * nanosPerToken)));
        }
    }
}
