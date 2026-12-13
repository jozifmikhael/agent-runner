package dev.agentrunner.controlplane.run.listener;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient;

import dev.agentrunner.controlplane.support.PostgresContainerConfig;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresContainerConfig.class)
class HealthIT {

    private static final String READINESS = "/actuator/health/readiness";
    private static final String LIVENESS = "/actuator/health/liveness";
    private static final Duration LISTEN_WAIT = Duration.ofSeconds(10);
    private static final Duration RECONNECT_WAIT = Duration.ofSeconds(15);

    private static final String UP_BODY = "{\"status\":\"UP\"}";
    private static final String DOWN_BODY = "{\"status\":\"DOWN\"}";

    @LocalManagementPort
    private int managementPort;

    @LocalServerPort
    private int serverPort;

    @Autowired
    private RunNotificationListener listener;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JdbcConnectionDetails connectionDetails;

    @Test
    void readinessIsUpOnceTheListenerIsListening() {
        awaitListening();

        var response = get(managementPort, READINESS);

        assertThat(response.status()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(UP_BODY);
    }

    @Test
    void readinessIsDownWhileTheListenerIsStoppedAndUpAfterRestart() {
        awaitListening();
        try {
            listener.stop();

            var down = get(managementPort, READINESS);

            assertThat(down.status()).isEqualTo(503);
            assertThat(down.body()).isEqualTo(DOWN_BODY);
        } finally {
            listener.start();
        }

        awaitReadiness(LISTEN_WAIT);
    }

    @Test
    void livenessStaysUpWhileTheListenerIsStopped() {
        awaitListening();
        try {
            listener.stop();

            var response = get(managementPort, LIVENESS);

            assertThat(response.status()).isEqualTo(200);
            assertThat(response.body()).isEqualTo(UP_BODY);
        } finally {
            listener.start();
        }
        awaitReadiness(LISTEN_WAIT);
    }

    @Test
    void readinessIsDownWhileTheListenerCannotReconnectAndUpOnceItCan() throws SQLException {
        awaitListening();
        var database = jdbcClient.sql("SELECT current_database()").query(String.class).single();
        try {
            setAllowConnections(database, false);
            var terminated = jdbcClient.sql("SELECT pg_terminate_backend(pid) "
                    + "FROM pg_stat_activity WHERE application_name = :name")
                    .param("name", listener.applicationName())
                    .query(Boolean.class)
                    .list();
            assertThat(terminated).containsExactly(true);

            Awaitility.await().atMost(RECONNECT_WAIT).until(() -> {
                var down = get(managementPort, READINESS);
                return down.status() == 503 && DOWN_BODY.equals(down.body());
            });
        } finally {
            setAllowConnections(database, true);
        }

        awaitReadiness(RECONNECT_WAIT);
    }

    @Test
    void healthBodyHasNoComponentDetails() {
        awaitListening();

        var response = get(managementPort, "/actuator/health");

        // Boot always lists the group names; they are fixed strings, not component names.
        assertThat(response.status()).isEqualTo(200);
        assertThat(response.body())
                .isEqualTo("{\"groups\":[\"liveness\",\"readiness\"],\"status\":\"UP\"}");
    }

    @Test
    void actuatorIsNotServedOnTheApiPort() {
        var response = get(serverPort, "/actuator/health");

        assertThat(response.status()).isEqualTo(404);
    }

    private void awaitListening() {
        Awaitility.await().atMost(LISTEN_WAIT).until(listener::isListening);
    }

    private void awaitReadiness(final Duration atMost) {
        Awaitility.await().atMost(atMost).until(() -> isReadinessUp());
    }

    // Postgres refuses to disallow connections for the database the session is connected to, so
    // this connects to the maintenance database. The name comes from current_database(), not input.
    private void setAllowConnections(final String database, final boolean allowed)
            throws SQLException {
        var maintenanceUrl = connectionDetails.getJdbcUrl().replace("/" + database, "/postgres");
        try (var connection = DriverManager.getConnection(maintenanceUrl,
                connectionDetails.getUsername(), connectionDetails.getPassword());
                var statement = connection.createStatement()) {
            statement.execute("ALTER DATABASE " + database + " WITH ALLOW_CONNECTIONS " + allowed);
        }
    }

    private boolean isReadinessUp() {
        var response = get(managementPort, READINESS);

        return response.status() == 200 && UP_BODY.equals(response.body());
    }

    private Response get(final int port, final String path) {
        var result = RestTestClient.bindToServer()
                .baseUrl("http://127.0.0.1:" + port)
                .build()
                .get()
                .uri(path)
                .exchange()
                .expectBody(String.class)
                .returnResult();

        return new Response(result.getStatus().value(), result.getResponseBody());
    }

    private record Response(int status, String body) {
    }
}
