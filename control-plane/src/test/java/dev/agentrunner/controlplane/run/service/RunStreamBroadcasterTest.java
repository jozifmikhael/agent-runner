package dev.agentrunner.controlplane.run.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import dev.agentrunner.controlplane.run.config.StreamProperties;
import dev.agentrunner.controlplane.run.entity.Run;
import dev.agentrunner.controlplane.run.entity.RunPriority;
import dev.agentrunner.controlplane.run.entity.RunStatus;
import dev.agentrunner.controlplane.run.repository.RunEventRepository;
import dev.agentrunner.controlplane.run.repository.RunRepository;

// Bounds a test that hangs on a blocked send, which would otherwise never fail.
@Timeout(20)
class RunStreamBroadcasterTest {

    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(5);
    private static final int TIMEOUT_MILLIS = 5000;

    private final RunRepository runRepository = mock(RunRepository.class);
    private final RunEventRepository runEventRepository = mock(RunEventRepository.class);
    private final RunStreamBroadcaster broadcaster = new RunStreamBroadcaster(runRepository,
            runEventRepository,
            new StreamProperties(Duration.ofMinutes(1), Duration.ofSeconds(15)));

    private final CountDownLatch releaseBlockedSends = new CountDownLatch(1);

    @AfterEach
    void stopDispatcher() {
        releaseBlockedSends.countDown();
        broadcaster.stopDispatching();
    }

    // The dispatcher is one FIFO thread, so once the later notification has been read, an earlier
    // one that had been queued would already have been read too.
    @Test
    void aNotificationWithNobodyConnectedReadsNothing() {
        var ignored = aRun();
        var observed = aRun();
        when(runRepository.findById(observed.id())).thenReturn(Optional.of(observed));

        broadcaster.runChanged(ignored.id());
        broadcaster.register();
        broadcaster.runChanged(observed.id());

        verify(runRepository, timeout(TIMEOUT_MILLIS)).findById(observed.id());
        verify(runRepository, never()).findById(ignored.id());
    }

    @Test
    void aNotificationReadsTheRowOnceHoweverManyClientsAreConnected() {
        var run = aRun();
        when(runRepository.findById(run.id())).thenReturn(Optional.of(run));
        broadcaster.register();
        broadcaster.register();
        broadcaster.register();

        broadcaster.runChanged(run.id());

        verify(runRepository, timeout(TIMEOUT_MILLIS).times(1)).findById(run.id());
    }

    @Test
    void anEventNotificationReadsTheEventRowOnce() {
        when(runEventRepository.findById(anyLong())).thenReturn(Optional.empty());
        broadcaster.register();

        broadcaster.runEventAppended(7L);

        verify(runEventRepository, timeout(TIMEOUT_MILLIS).times(1)).findById(7L);
    }

    // An emitter that already ended throws on send; it must be dropped alone, not take the
    // others or the dispatcher with it.
    @Test
    void aFailedSendDropsThatEmitterAndKeepsTheOthers() {
        var run = aRun();
        when(runRepository.findById(run.id())).thenReturn(Optional.of(run));
        var ended = broadcaster.register();
        broadcaster.register();
        ended.complete();

        broadcaster.runChanged(run.id());

        Awaitility.await()
                .atMost(TEST_TIMEOUT)
                .until(() -> broadcaster.emitterCount() == 1);
        assertThat(broadcaster.emitterCount()).isEqualTo(1);
    }

    // A servlet write to a client that never reads blocks, so one stuck client must not hold up
    // the others.
    @Test
    void aClientWhoseSendBlocksDoesNotDelayDeliveryToAnotherClient() throws InterruptedException {
        var run = aRun();
        when(runRepository.findById(run.id())).thenReturn(Optional.of(run));
        var stuck = new FakeEmitter(releaseBlockedSends);
        var healthy = new FakeEmitter(null);
        broadcaster.register(stuck);
        broadcaster.register(healthy);
        stuck.awaitSendStarted();

        broadcaster.runChanged(run.id());

        Awaitility.await()
                .atMost(TEST_TIMEOUT)
                .until(() -> healthy.hasReceived(run.id().toString()));
    }

    // The scheduler thread that sends keep-alives also runs the lease sweep, so it must never
    // wait on a client.
    @Test
    void aClientWhoseSendBlocksDoesNotDelayAKeepAliveTick() throws InterruptedException {
        var stuck = new FakeEmitter(releaseBlockedSends);
        var healthy = new FakeEmitter(null);
        broadcaster.register(stuck);
        broadcaster.register(healthy);
        stuck.awaitSendStarted();

        assertTimeoutPreemptively(TEST_TIMEOUT, broadcaster::sendKeepAlive);

        Awaitility.await()
                .atMost(TEST_TIMEOUT)
                .until(() -> healthy.hasReceived("keep-alive"));
    }

    @Test
    void aClientWhoseOutboxOverflowsIsCompletedAndDroppedWhileOthersStay()
            throws InterruptedException {
        var stuck = new FakeEmitter(releaseBlockedSends);
        var healthy = new FakeEmitter(null);
        broadcaster.register(stuck);
        broadcaster.register(healthy);
        // Its first send is in flight and blocked, so its outbox is empty and then fills up. The
        // healthy client is waited on after every tick so its own outbox never fills.
        stuck.awaitSendStarted();
        Awaitility.await().atMost(TEST_TIMEOUT).until(() -> healthy.hasReceived("connected"));
        for (var i = 0; i < RunStreamBroadcaster.CLIENT_BUFFER_EVENTS; i++) {
            broadcaster.sendKeepAlive();
            var expected = i + 1;
            Awaitility.await()
                    .atMost(TEST_TIMEOUT)
                    .until(() -> healthy.keepAlivesReceived() == expected);
        }
        assertThat(stuck.isCompleted()).isFalse();

        broadcaster.sendKeepAlive();

        Awaitility.await()
                .atMost(TEST_TIMEOUT)
                .until(stuck::isCompleted);
        assertThat(broadcaster.emitterCount()).isEqualTo(1);
        assertThat(healthy.isCompleted()).isFalse();
    }

    @Test
    void aStreamRegisteredAfterTheContextStartsClosingIsCompletedAtOnce() {
        broadcaster.completeStreams();
        var late = new FakeEmitter(null);

        broadcaster.register(late);

        Awaitility.await().atMost(TEST_TIMEOUT).until(late::isCompleted);
        assertThat(broadcaster.emitterCount()).isZero();
    }

    @Test
    void aSendThatFailsUnexpectedlyDropsAndCompletesThatClient() {
        var broken = new FakeEmitter(null);
        broken.failSendsWith(new IllegalArgumentException("unexpected"));

        broadcaster.register(broken);

        // The failure is left to escape the sender thread so it is seen; Awaitility would
        // otherwise fail the wait on that uncaught exception.
        Awaitility.await()
                .dontCatchUncaughtExceptions()
                .atMost(TEST_TIMEOUT)
                .until(broken::isCompleted);
        assertThat(broadcaster.emitterCount()).isZero();
    }

    // After an IOException the container is already ending the stream, and completing it from
    // this side races that and throws in Tomcat.
    @Test
    void aSendThatFailsWithAnIOExceptionDropsTheClientWithoutCompletingIt()
            throws InterruptedException {
        var dead = new FakeEmitter(null);
        dead.failSendsWith(new IOException("Broken pipe"));

        broadcaster.register(dead);
        dead.joinSender();

        assertThat(broadcaster.emitterCount()).isZero();
        assertThat(dead.isCompleted()).isFalse();
    }

    private Run aRun() {
        var now = Instant.now();

        return new Run(UUID.randomUUID(), "task", RunStatus.QUEUED, null, 0, null, null, null,
                null, now, now, RunPriority.NORMAL, List.of(), null);
    }

    // Blocks every send until the latch opens; a null latch never blocks.
    private static final class FakeEmitter extends SseEmitter {

        private final CountDownLatch release;
        private final CountDownLatch sendStarted = new CountDownLatch(1);
        private final List<String> sent = new CopyOnWriteArrayList<>();
        private final AtomicBoolean completed = new AtomicBoolean();
        private volatile Exception sendFailure;
        private volatile Thread sender;

        FakeEmitter(final CountDownLatch release) {
            this.release = release;
        }

        @Override
        public void send(final SseEventBuilder builder) throws IOException {
            sender = Thread.currentThread();
            sendStarted.countDown();
            if (sendFailure instanceof IOException failure) {
                throw failure;
            }
            if (sendFailure instanceof RuntimeException failure) {
                throw failure;
            }
            if (release != null) {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
            }
            sent.add(builder.build()
                    .stream()
                    .map((data) -> String.valueOf(data.getData()))
                    .collect(Collectors.joining()));
        }

        @Override
        public void complete() {
            completed.set(true);
        }

        void awaitSendStarted() throws InterruptedException {
            assertThat(sendStarted.await(TEST_TIMEOUT.toMillis(),
                    TimeUnit.MILLISECONDS)).isTrue();
        }

        boolean hasReceived(final String text) {
            return sent.stream().anyMatch((message) -> message.contains(text));
        }

        void failSendsWith(final Exception failure) {
            sendFailure = failure;
        }

        void joinSender() throws InterruptedException {
            awaitSendStarted();
            sender.join(TEST_TIMEOUT.toMillis());
            assertThat(sender.isAlive()).isFalse();
        }

        long keepAlivesReceived() {
            return sent.stream().filter((message) -> message.contains("keep-alive")).count();
        }

        boolean isCompleted() {
            return completed.get();
        }
    }
}
