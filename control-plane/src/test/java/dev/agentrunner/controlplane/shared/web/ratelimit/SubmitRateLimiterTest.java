package dev.agentrunner.controlplane.shared.web.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class SubmitRateLimiterTest {

    private static final int PER_MINUTE = 60;
    private static final long NANOS_PER_SECOND = Duration.ofSeconds(1).toNanos();

    private final AtomicLong clock = new AtomicLong();

    @Test
    void allowsCapacityInABurst() {
        var limiter = limiter(3);

        assertThat(limiter.tryAcquire("a")).isEmpty();
        assertThat(limiter.tryAcquire("a")).isEmpty();
        assertThat(limiter.tryAcquire("a")).isEmpty();
        assertThat(limiter.tryAcquire("a")).isPresent();
    }

    @Test
    void refusesTheNextWithRetryAfterOfOneSecond() {
        var limiter = limiter(PER_MINUTE);
        drain(limiter, "a", PER_MINUTE);

        assertThat(limiter.tryAcquire("a")).isEqualTo(Optional.of(Duration.ofSeconds(1)));
    }

    @Test
    void refillsOverTime() {
        var limiter = limiter(PER_MINUTE);
        drain(limiter, "a", PER_MINUTE);

        advanceMillis(400);
        assertThat(limiter.tryAcquire("a")).isEqualTo(Optional.of(Duration.ofMillis(600)));

        advanceMillis(600);
        assertThat(limiter.tryAcquire("a")).isEmpty();
        assertThat(limiter.tryAcquire("a")).isPresent();
    }

    @Test
    void refillNeverExceedsCapacity() {
        var limiter = limiter(3);
        drain(limiter, "a", 3);

        advanceMillis(Duration.ofHours(1).toMillis());

        drain(limiter, "a", 3);
        assertThat(limiter.tryAcquire("a")).isPresent();
    }

    @Test
    void aClockThatGoesBackwardsMintsNoTokens() {
        var limiter = limiter(PER_MINUTE);
        advanceMillis(10_000);
        drain(limiter, "a", PER_MINUTE);

        advanceMillis(-5_000);
        assertThat(limiter.tryAcquire("a")).isPresent();

        advanceMillis(5_500);
        assertThat(limiter.tryAcquire("a")).isEqualTo(Optional.of(Duration.ofMillis(500)));
    }

    @Test
    void bucketsAreIndependentPerClient() {
        var limiter = limiter(1);

        assertThat(limiter.tryAcquire("a")).isEmpty();
        assertThat(limiter.tryAcquire("a")).isPresent();
        assertThat(limiter.tryAcquire("b")).isEmpty();
    }

    @Test
    @Timeout(30)
    void concurrentAcquiresNeverExceedCapacity() throws Exception {
        var threads = 16;
        var perThread = 10;
        var limiter = limiter(PER_MINUTE);
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(threads);
        try {
            var futures = new ArrayList<Future<Integer>>();
            for (var i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    var granted = 0;
                    for (var j = 0; j < perThread; j++) {
                        if (limiter.tryAcquire("a").isEmpty()) {
                            granted++;
                        }
                    }

                    return granted;
                }));
            }
            start.countDown();
            var granted = 0;
            for (var future : futures) {
                granted += future.get(20, TimeUnit.SECONDS);
            }

            assertThat(granted).isEqualTo(PER_MINUTE);
        } finally {
            pool.shutdownNow();
        }
    }

    private SubmitRateLimiter limiter(final int submitPerMinute) {
        return new SubmitRateLimiter(new RateLimitProperties(submitPerMinute), clock::get);
    }

    private static void drain(final SubmitRateLimiter limiter, final String client,
            final int count) {
        IntStream.range(0, count)
                .forEach((i) -> assertThat(limiter.tryAcquire(client)).isEmpty());
    }

    private void advanceMillis(final long millis) {
        clock.addAndGet(millis * NANOS_PER_SECOND / 1000);
    }
}
