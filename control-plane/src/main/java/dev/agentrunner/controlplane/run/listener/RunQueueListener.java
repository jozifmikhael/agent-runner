package dev.agentrunner.controlplane.run.listener;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.postgresql.PGConnection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import dev.agentrunner.controlplane.run.service.ClaimSignal;

/**
 * Holds one dedicated connection, outside the Hikari pool, that {@code LISTEN}s for the
 * {@code run_queued} notification and signals waiting claims. A pooled connection cannot do this:
 * it would be lent out and returned, and notifications only reach the session that listens.
 * Connection details come from {@link JdbcConnectionDetails}, so they follow whatever the
 * application's datasource is configured with, including a Testcontainers service connection.
 */
@Component
public class RunQueueListener implements SmartLifecycle {

    // Must match the channel in V8__AddNotifyOnRunQueued.sql.
    static final String CHANNEL = "run_queued";
    static final String APPLICATION_NAME = "agent-runner-queue-listener";

    private static final Logger log = LoggerFactory.getLogger(RunQueueListener.class);

    // Bounds how long stop() waits for the thread: a blocked read cannot be interrupted, so the
    // loop checks for a stop request between polls. A notification still returns at once.
    private static final int NOTIFICATION_POLL_MILLIS = 500;
    private static final int CONNECT_TIMEOUT_SECONDS = 10;
    private static final Duration INITIAL_RECONNECT_DELAY = Duration.ofMillis(100);
    private static final Duration MAX_RECONNECT_DELAY = Duration.ofSeconds(10);
    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(15);

    private final JdbcConnectionDetails connectionDetails;
    private final ClaimSignal claimSignal;

    private volatile boolean running;
    private volatile CountDownLatch stopRequested = new CountDownLatch(1);
    private Thread listenerThread;

    public RunQueueListener(final JdbcConnectionDetails connectionDetails,
            final ClaimSignal claimSignal) {
        this.connectionDetails = connectionDetails;
        this.claimSignal = claimSignal;
    }

    @Override
    public void start() {
        stopRequested = new CountDownLatch(1);
        running = true;
        listenerThread = Thread.ofPlatform()
                .name(APPLICATION_NAME)
                .daemon()
                .start(this::listenUntilStopped);
    }

    @Override
    public void stop() {
        running = false;
        stopRequested.countDown();
        try {
            listenerThread.join(STOP_TIMEOUT);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private void listenUntilStopped() {
        var delay = INITIAL_RECONNECT_DELAY;

        while (running) {
            try (var connection = connect()) {
                listen(connection);
                // Anything queued while no connection was listening sent its notification to
                // nobody, so wake the waiters once now rather than leave them to their deadline.
                claimSignal.signal();
                delay = INITIAL_RECONNECT_DELAY;
                signalOnNotifications(connection);
            } catch (SQLException e) {
                log.warn("Run queue listener lost its connection, reconnecting in {} ms: {}",
                        delay.toMillis(), e.getMessage());
            }

            if (awaitStopFor(delay)) {
                return;
            }
            delay = nextDelay(delay);
        }
    }

    private Connection connect() throws SQLException {
        var properties = new Properties();
        properties.setProperty("user", connectionDetails.getUsername());
        properties.setProperty("password", connectionDetails.getPassword());
        properties.setProperty("ApplicationName", APPLICATION_NAME);
        properties.setProperty("connectTimeout", String.valueOf(CONNECT_TIMEOUT_SECONDS));

        return DriverManager.getConnection(connectionDetails.getJdbcUrl(), properties);
    }

    private void listen(final Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute("LISTEN " + CHANNEL);
        }
    }

    private void signalOnNotifications(final Connection connection) throws SQLException {
        var pgConnection = connection.unwrap(PGConnection.class);

        while (running) {
            var notifications = pgConnection.getNotifications(NOTIFICATION_POLL_MILLIS);
            if (notifications != null && notifications.length > 0) {
                claimSignal.signal();
            }
        }
    }

    private boolean awaitStopFor(final Duration delay) {
        try {
            return stopRequested.await(delay.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return true;
        }
    }

    private static Duration nextDelay(final Duration delay) {
        var doubled = delay.multipliedBy(2);

        return doubled.compareTo(MAX_RECONNECT_DELAY) > 0 ? MAX_RECONNECT_DELAY : doubled;
    }
}
