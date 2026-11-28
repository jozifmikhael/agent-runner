package dev.agentrunner.controlplane.run.listener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.test.util.ReflectionTestUtils;

import dev.agentrunner.controlplane.run.config.ClaimProperties;
import dev.agentrunner.controlplane.run.service.ClaimSignal;

class RunQueueListenerTest {

    private static final Duration RETRY_AFTER = Duration.ofSeconds(2);
    private static final int POLLS_BEFORE_STOP = 3;

    private final ClaimSignal claimSignal = new ClaimSignal();
    private final Connection connection = mock(Connection.class);
    private final PGConnection pgConnection = mock(PGConnection.class);

    @BeforeEach
    void connectionExposesItsDriverInterface() throws SQLException {
        when(connection.unwrap(PGConnection.class)).thenReturn(pgConnection);
    }

    @Test
    void aFailedLivenessCheckEndsTheListenLoopSoTheListenerReconnects() throws SQLException {
        var listener = runningListener(Duration.ZERO);
        when(connection.isValid(anyInt())).thenReturn(false);
        // Bounds the loop, so a listener that never probes fails the test instead of hanging it.
        stopAfterPolls(listener, POLLS_BEFORE_STOP);

        assertThatThrownBy(() -> listener.signalOnNotifications(connection))
                .isInstanceOf(SQLException.class);
    }

    @Test
    void aPassingLivenessCheckKeepsListening() throws SQLException {
        var listener = runningListener(Duration.ZERO);
        when(connection.isValid(anyInt())).thenReturn(true);
        stopAfterPolls(listener, POLLS_BEFORE_STOP);

        listener.signalOnNotifications(connection);

        verify(connection, atLeastOnce()).isValid(anyInt());
    }

    @Test
    void theConnectionIsNotProbedBeforeTheHealthIntervalElapses() throws SQLException {
        var listener = runningListener(Duration.ofHours(1));
        stopAfterPolls(listener, POLLS_BEFORE_STOP);

        listener.signalOnNotifications(connection);

        verify(connection, never()).isValid(anyInt());
    }

    @Test
    void aNotificationSignalsWaitingClaims() throws SQLException {
        var listener = runningListener(Duration.ofHours(1));
        var generationBefore = claimSignal.currentGeneration();
        var polls = new AtomicInteger();
        when(pgConnection.getNotifications(anyInt())).thenAnswer((invocation) -> {
            ReflectionTestUtils.setField(listener, "running", false);
            return polls.getAndIncrement() == 0
                    ? new PGNotification[] { mock(PGNotification.class) }
                    : new PGNotification[0];
        });

        listener.signalOnNotifications(connection);

        assertThat(claimSignal.currentGeneration()).isGreaterThan(generationBefore);
    }

    private RunQueueListener runningListener(final Duration healthInterval) {
        var listener = new RunQueueListener(mock(JdbcConnectionDetails.class), claimSignal,
                new ClaimProperties(RETRY_AFTER, healthInterval));
        ReflectionTestUtils.setField(listener, "running", true);

        return listener;
    }

    // Ends the loop deterministically once it has polled the given number of times.
    private void stopAfterPolls(final RunQueueListener listener, final int polls)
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
