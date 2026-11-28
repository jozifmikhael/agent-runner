package dev.agentrunner.controlplane.run.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

class ClaimSignalTest {

    private static final Duration NEVER_REACHED = Duration.ofSeconds(30);
    private static final Duration SHORT_WAIT = Duration.ofMillis(50);
    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(5);

    private final ClaimSignal claimSignal = new ClaimSignal();

    @Test
    void awaitReturnsAtOnceWhenSignalledSinceTheGenerationWasRead() throws InterruptedException {
        var seen = claimSignal.currentGeneration();
        claimSignal.signal();

        var startedAt = System.nanoTime();
        claimSignal.awaitSignalAfter(seen, NEVER_REACHED);

        assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isLessThan(TEST_TIMEOUT);
    }

    @Test
    void awaitIsWokenBySignalFromAnotherThread() throws Exception {
        var seen = claimSignal.currentGeneration();
        var waiter = CompletableFuture.runAsync(() -> awaitUninterrupted(seen, NEVER_REACHED));
        awaitWaiters(1);

        claimSignal.signal();

        waiter.get(TEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    }

    @Test
    void awaitReturnsAfterTheTimeoutWhenNothingSignals() throws InterruptedException {
        var seen = claimSignal.currentGeneration();

        var startedAt = System.nanoTime();
        claimSignal.awaitSignalAfter(seen, SHORT_WAIT);

        assertThat(Duration.ofNanos(System.nanoTime() - startedAt))
                .isGreaterThanOrEqualTo(SHORT_WAIT);
    }

    @Test
    void signalWakesEveryWaiter() throws Exception {
        var waiterCount = 3;
        var seen = claimSignal.currentGeneration();
        var waiters = IntStream.range(0, waiterCount)
                .mapToObj((i) -> CompletableFuture
                        .runAsync(() -> awaitUninterrupted(seen, NEVER_REACHED)))
                .toList();
        awaitWaiters(waiterCount);

        claimSignal.signal();

        for (var waiter : waiters) {
            waiter.get(TEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        }
    }

    @Test
    void waiterCountDropsBackToZeroOnceTheWaiterIsWoken() throws Exception {
        var seen = claimSignal.currentGeneration();
        var waiter = CompletableFuture.runAsync(() -> awaitUninterrupted(seen, NEVER_REACHED));
        awaitWaiters(1);

        claimSignal.signal();
        waiter.get(TEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS);

        assertThat(claimSignal.waiterCount()).isZero();
    }

    private void awaitWaiters(final int expected) {
        Awaitility.await()
                .atMost(TEST_TIMEOUT)
                .until(() -> claimSignal.waiterCount() == expected);
    }

    private void awaitUninterrupted(final long seen, final Duration timeout) {
        try {
            claimSignal.awaitSignalAfter(seen, timeout);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
