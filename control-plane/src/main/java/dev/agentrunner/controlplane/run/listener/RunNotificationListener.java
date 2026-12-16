package dev.agentrunner.controlplane.run.listener;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import dev.agentrunner.controlplane.run.config.ClaimProperties;
import dev.agentrunner.controlplane.run.service.ClaimSignal;
import dev.agentrunner.controlplane.run.service.RunStreamBroadcaster;

/**
 * Holds one dedicated connection, outside the Hikari pool, that {@code LISTEN}s on every channel
 * the database notifies on and hands each notification to its consumer: {@code run_queued} wakes
 * waiting claims, {@code run_changed} and {@code run_event_appended} feed the run stream. A pooled
 * connection cannot do this: it would be lent out and returned, and notifications only reach the
 * session that listens. Connection details come from {@link JdbcConnectionDetails}, so they
 * follow whatever the application's datasource is configured with, including a Testcontainers
 * service connection.
 *
 * <p>An idle listener writes nothing, so a connection that dies without a FIN or RST (a NAT or
 * firewall timeout, a suspended VM) looks exactly like an empty queue. It is therefore probed
 * every {@code listener-health-interval}, and TCP keepalive is on as a second net.
 */
@Component
public class RunNotificationListener implements SmartLifecycle {

    // Must match the channels in V8__AddNotifyOnRunQueued.sql and
    // V9__AddRunChangeNotificationsAndListIndex.sql.
    static final String RUN_QUEUED_CHANNEL = "run_queued";
    static final String RUN_CHANGED_CHANNEL = "run_changed";
    static final String RUN_EVENT_APPENDED_CHANNEL = "run_event_appended";
    static final List<String> CHANNELS = List.of(RUN_QUEUED_CHANNEL, RUN_CHANGED_CHANNEL,
            RUN_EVENT_APPENDED_CHANNEL);
    static final String APPLICATION_NAME_PREFIX = "agent-runner-notification-listener";

    private static final Logger log = LoggerFactory.getLogger(RunNotificationListener.class);

    // Bounds how long stop() waits for the thread: a blocked read cannot be interrupted, so the
    // loop checks for a stop request between polls. A notification still returns at once.
    private static final int NOTIFICATION_POLL_MILLIS = 500;
    private static final int CONNECT_TIMEOUT_SECONDS = 10;
    private static final int LIVENESS_TIMEOUT_SECONDS = 5;
    private static final Duration INITIAL_RECONNECT_DELAY = Duration.ofMillis(100);
    private static final Duration MAX_RECONNECT_DELAY = Duration.ofSeconds(10);
    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(15);

    // Below Boot's web server lifecycles (DEFAULT_PHASE and DEFAULT_PHASE - 1024), so the listener
    // starts before requests arrive and stops only after graceful shutdown has drained them:
    // parked claims keep getting wake-ups while they finish.
    private static final int LIFECYCLE_PHASE = SmartLifecycle.DEFAULT_PHASE - 4096;

    private final JdbcConnectionDetails connectionDetails;
    private final ClaimSignal claimSignal;
    private final RunStreamBroadcaster runStreamBroadcaster;
    private final Duration healthInterval;
    private final String applicationName = APPLICATION_NAME_PREFIX + "-"
            + UUID.randomUUID().toString().substring(0, 8);

    private volatile boolean running;
    // True only while a connection holds every LISTEN; read by the readiness health check.
    private volatile boolean listening;
    private volatile CountDownLatch stopRequested = new CountDownLatch(1);
    private Thread listenerThread;

    public RunNotificationListener(final JdbcConnectionDetails connectionDetails,
            final ClaimSignal claimSignal, final RunStreamBroadcaster runStreamBroadcaster,
            final ClaimProperties claimProperties) {
        this.connectionDetails = connectionDetails;
        this.claimSignal = claimSignal;
        this.runStreamBroadcaster = runStreamBroadcaster;
        this.healthInterval = claimProperties.listenerHealthInterval();
    }

    // Unique per instance so a test, or an operator, can tell this listener's backend from the
    // listeners of other application contexts sharing one database.
    String applicationName() {
        return applicationName;
    }

    @Override
    public void start() {
        stopRequested = new CountDownLatch(1);
        running = true;
        listenerThread = Thread.ofPlatform()
                .name(APPLICATION_NAME_PREFIX)
                .daemon()
                .start(this::listenUntilStopped);
    }

    @Override
    public void stop() {
        running = false;
        listening = false;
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

    public boolean isListening() {
        return listening;
    }

    @Override
    public int getPhase() {
        return LIFECYCLE_PHASE;
    }

    private void listenUntilStopped() {
        var delay = INITIAL_RECONNECT_DELAY;

        while (running) {
            try (var connection = connect()) {
                listen(connection);
                listening = true;
                // Anything queued while no connection was listening sent its notification to
                // nobody, so wake the waiters once now rather than leave them to their deadline.
                claimSignal.signal();
                delay = INITIAL_RECONNECT_DELAY;
                dispatchNotifications(connection);
            } catch (SQLException e) {
                log.warn("Run notification listener lost its connection, reconnecting in {} ms: {}",
                        delay.toMillis(), e.getMessage());
            } catch (RuntimeException e) {
                // Anything unexpected must not end the thread: with no listener, every claim
                // would silently wait out its deadline.
                log.error("Run notification listener failed unexpectedly, reconnecting in {} ms",
                        delay.toMillis(), e);
            } finally {
                // After the connection closes, so it is never true without a connection.
                listening = false;
            }

            if (awaitStopFor(delay)) {
                return;
            }
            delay = nextDelay(delay);
        }
    }

    private Connection connect() throws SQLException {
        var properties = new Properties();
        if (connectionDetails.getUsername() != null) {
            properties.setProperty("user", connectionDetails.getUsername());
        }
        if (connectionDetails.getPassword() != null) {
            properties.setProperty("password", connectionDetails.getPassword());
        }
        properties.setProperty("ApplicationName", applicationName);
        properties.setProperty("connectTimeout", String.valueOf(CONNECT_TIMEOUT_SECONDS));
        properties.setProperty("tcpKeepAlive", "true");

        return DriverManager.getConnection(connectionDetails.getJdbcUrl(), properties);
    }

    private void listen(final Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            for (var channel : CHANNELS) {
                statement.execute("LISTEN " + channel);
            }
        }
    }

    void dispatchNotifications(final Connection connection) throws SQLException {
        var pgConnection = connection.unwrap(PGConnection.class);
        var lastHealthCheck = System.nanoTime();

        while (running) {
            var notifications = pgConnection.getNotifications(NOTIFICATION_POLL_MILLIS);
            if (notifications != null) {
                Arrays.stream(notifications).forEach(this::dispatch);
            }

            if (System.nanoTime() - lastHealthCheck >= healthInterval.toNanos()) {
                requireAlive(connection);
                lastHealthCheck = System.nanoTime();
            }
        }
    }

    // The stream channels carry the row id as payload; run_queued carries none and is a hint only,
    // so any number of them in one poll wake the waiters just as well as one.
    private void dispatch(final PGNotification notification) {
        try {
            switch (notification.getName()) {
                case RUN_QUEUED_CHANNEL -> claimSignal.signal();
                case RUN_CHANGED_CHANNEL -> runStreamBroadcaster
                        .runChanged(UUID.fromString(notification.getParameter()));
                case RUN_EVENT_APPENDED_CHANNEL -> runStreamBroadcaster
                        .runEventAppended(Long.parseLong(notification.getParameter()));
                default -> log.warn("Ignoring notification on unexpected channel {}",
                        notification.getName());
            }
        } catch (IllegalArgumentException e) {
            // Anyone who can run NOTIFY can send a bad payload; one must not cost the rest of the
            // batch, or the connection. NumberFormatException is an IllegalArgumentException.
            log.warn("Skipping notification on channel {} with a malformed payload",
                    notification.getName());
        }
    }

    // isValid round-trips to the server under a network timeout, so it fails on a half-open
    // connection where getNotifications would just keep returning nothing.
    private void requireAlive(final Connection connection) throws SQLException {
        if (!connection.isValid(LIVENESS_TIMEOUT_SECONDS)) {
            throw new SQLException("Liveness check failed");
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
