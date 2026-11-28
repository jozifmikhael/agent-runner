package dev.agentrunner.controlplane.run.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import dev.agentrunner.controlplane.run.config.StreamProperties;
import dev.agentrunner.controlplane.run.entity.Run;
import dev.agentrunner.controlplane.run.entity.RunStatus;
import dev.agentrunner.controlplane.run.repository.RunEventRepository;
import dev.agentrunner.controlplane.run.repository.RunRepository;

class RunStreamBroadcasterTest {

    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(5);
    private static final int TIMEOUT_MILLIS = 5000;

    private final RunRepository runRepository = mock(RunRepository.class);
    private final RunEventRepository runEventRepository = mock(RunEventRepository.class);
    private final RunStreamBroadcaster broadcaster = new RunStreamBroadcaster(runRepository,
            runEventRepository,
            new StreamProperties(Duration.ofMinutes(1), Duration.ofSeconds(15)));

    @AfterEach
    void stopDispatcher() {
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

    private Run aRun() {
        var now = Instant.now();

        return new Run(UUID.randomUUID(), "task", RunStatus.QUEUED, null, 0, null, null, null,
                null, now, now);
    }
}
