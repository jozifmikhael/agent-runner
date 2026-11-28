package dev.agentrunner.controlplane.run.service;

import java.time.Duration;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import org.springframework.stereotype.Component;

/**
 * Wakes claims that are waiting for work. It is only a hint: a woken claim still has to win the
 * run through {@code FOR UPDATE SKIP LOCKED}, so a lost or spurious signal costs latency, never
 * correctness.
 *
 * <p>A waiter reads the generation <em>before</em> its claim attempt and waits for it to move on.
 * A signal landing between the attempt and the wait has already moved the generation, so the wait
 * returns at once instead of sleeping through it.
 */
@Component
public class ClaimSignal {

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition signalled = lock.newCondition();
    private long generation;
    private int waiterCount;

    public long currentGeneration() {
        lock.lock();
        try {
            return generation;
        } finally {
            lock.unlock();
        }
    }

    public void signal() {
        lock.lock();
        try {
            generation++;
            signalled.signalAll();
        } finally {
            lock.unlock();
        }
    }

    public void awaitSignalAfter(final long seenGeneration, final Duration timeout)
            throws InterruptedException {
        lock.lock();
        try {
            var remainingNanos = timeout.toNanos();
            waiterCount++;
            try {
                while (generation == seenGeneration && remainingNanos > 0) {
                    remainingNanos = signalled.awaitNanos(remainingNanos);
                }
            } finally {
                waiterCount--;
            }
        } finally {
            lock.unlock();
        }
    }

    // Lets tests wait until a claim is parked instead of sleeping and hoping.
    public int waiterCount() {
        lock.lock();
        try {
            return waiterCount;
        } finally {
            lock.unlock();
        }
    }
}
