package dev.agentrunner.controlplane.run.listener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.test.util.ReflectionTestUtils;

import dev.agentrunner.controlplane.run.config.ClaimProperties;
import dev.agentrunner.controlplane.run.service.ClaimSignal;
import dev.agentrunner.controlplane.run.service.RunStreamBroadcaster;

class RunNotificationListenerTest {

    private static final Duration RETRY_AFTER = Duration.ofSeconds(2);
    private static final int POLLS_BEFORE_STOP = 3;

    private final ClaimSignal claimSignal = new ClaimSignal();
    private final RunStreamBroadcaster broadcaster = mock(RunStreamBroadcaster.class);
    private final Connection connection = mock(Connection.class);
    private final PGConnection pgConnection = mock(PGConnection.class);

    @BeforeEach
    void connectionExposesItsDriverInterface() throws SQLException {
        when(connection.unwrap(PGConnection.class)).thenReturn(pgConnection);
    }

    @Test
    void isNotListeningBeforeStart() {
        var listener = runningListener(Duration.ofHours(1));

        assertThat(listener.isListening()).isFalse();
    }

    @Test
    void aFailedLivenessCheckEndsTheListenLoopSoTheListenerReconnects() throws SQLException {
        var listener = runningListener(Duration.ZERO);
        when(connection.isValid(anyInt())).thenReturn(false);
        // Bounds the loop, so a listener that never probes fails the test instead of hanging it.
        stopAfterPolls(listener, POLLS_BEFORE_STOP);

        assertThatThrownBy(() -> listener.dispatchNotifications(connection))
                .isInstanceOf(SQLException.class);
    }

    @Test
    void aPassingLivenessCheckKeepsListening() throws SQLException {
        var listener = runningListener(Duration.ZERO);
        when(connection.isValid(anyInt())).thenReturn(true);
        stopAfterPolls(listener, POLLS_BEFORE_STOP);

        listener.dispatchNotifications(connection);

        verify(connection, atLeastOnce()).isValid(anyInt());
    }

    @Test
    void theConnectionIsNotProbedBeforeTheHealthIntervalElapses() throws SQLException {
        var listener = runningListener(Duration.ofHours(1));
        stopAfterPolls(listener, POLLS_BEFORE_STOP);

        listener.dispatchNotifications(connection);

        verify(connection, never()).isValid(anyInt());
    }

    @Test
    void aRunQueuedNotificationSignalsWaitingClaims() throws SQLException {
        var listener = runningListener(Duration.ofHours(1));
        var generationBefore = claimSignal.currentGeneration();
        deliverOnce(listener, notification("run_queued", ""));

        listener.dispatchNotifications(connection);

        assertThat(claimSignal.currentGeneration()).isGreaterThan(generationBefore);
        verifyNoInteractions(broadcaster);
    }

    @Test
    void aRunChangedNotificationTellsTheBroadcasterTheRunIdAndDoesNotWakeClaims()
            throws SQLException {
        var listener = runningListener(Duration.ofHours(1));
        var generationBefore = claimSignal.currentGeneration();
        var runId = UUID.randomUUID();
        deliverOnce(listener, notification("run_changed", runId.toString()));

        listener.dispatchNotifications(connection);

        verify(broadcaster).runChanged(runId);
        assertThat(claimSignal.currentGeneration()).isEqualTo(generationBefore);
    }

    @Test
    void aRunEventAppendedNotificationTellsTheBroadcasterTheEventId() throws SQLException {
        var listener = runningListener(Duration.ofHours(1));
        deliverOnce(listener, notification("run_event_appended", "42"));

        listener.dispatchNotifications(connection);

        verify(broadcaster).runEventAppended(42L);
    }

    @Test
    void severalNotificationsInOnePollAreAllDispatched() throws SQLException {
        var listener = runningListener(Duration.ofHours(1));
        var firstRunId = UUID.randomUUID();
        var secondRunId = UUID.randomUUID();
        deliverOnce(listener, notification("run_changed", firstRunId.toString()),
                notification("run_changed", secondRunId.toString()));

        listener.dispatchNotifications(connection);

        verify(broadcaster).runChanged(firstRunId);
        verify(broadcaster).runChanged(secondRunId);
    }

    @Test
    void aMalformedPayloadIsSkippedAndTheRestOfTheBatchStillDispatched() throws SQLException {
        var listener = runningListener(Duration.ofHours(1));
        var generationBefore = claimSignal.currentGeneration();
        var runId = UUID.randomUUID();
        deliverOnce(listener, notification("run_changed", "x"),
                notification("run_event_appended", "x"), notification("run_queued", ""),
                notification("run_changed", runId.toString()));

        listener.dispatchNotifications(connection);

        verify(broadcaster).runChanged(runId);
        assertThat(claimSignal.currentGeneration()).isGreaterThan(generationBefore);
    }

    private RunNotificationListener runningListener(final Duration healthInterval) {
        var listener = new RunNotificationListener(mock(JdbcConnectionDetails.class), claimSignal,
                broadcaster, new ClaimProperties(RETRY_AFTER, healthInterval));
        ReflectionTestUtils.setField(listener, "running", true);

        return listener;
    }

    // Delivers the notifications on the first poll and ends the loop after it.
    private void deliverOnce(final RunNotificationListener listener,
            final PGNotification... notifications) throws SQLException {
        var polls = new AtomicInteger();
        when(pgConnection.getNotifications(anyInt())).thenAnswer((invocation) -> {
            ReflectionTestUtils.setField(listener, "running", false);
            return polls.getAndIncrement() == 0 ? notifications : new PGNotification[0];
        });
    }

    private PGNotification notification(final String channel, final String payload) {
        var notification = mock(PGNotification.class);
        when(notification.getName()).thenReturn(channel);
        when(notification.getParameter()).thenReturn(payload);

        return notification;
    }

    // Ends the loop deterministically once it has polled the given number of times.
    private void stopAfterPolls(final RunNotificationListener listener, final int polls)
            throws SQLException {
        var seen = new AtomicInteger();
        when(pgConnection.getNotifications(anyInt())).thenAnswer((invocation) -> {
            if (seen.incrementAndGet() >= polls) {
                ReflectionTestUtils.setField(listener, "running", false);
            }
            return new PGNotification[0];
        });
    }
}
