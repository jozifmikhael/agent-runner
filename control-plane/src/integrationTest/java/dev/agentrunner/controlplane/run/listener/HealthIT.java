package dev.agentrunner.controlplane.run.listener;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import dev.agentrunner.controlplane.support.PostgresContainerConfig;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresContainerConfig.class)
class HealthIT {

    private static final String READINESS = "/actuator/health/readiness";
    private static final String LIVENESS = "/actuator/health/liveness";
    private static final Duration LISTEN_WAIT = Duration.ofSeconds(10);
    private static final Duration RECONNECT_WAIT = Duration.ofSeconds(15);

    private final HttpClient http = HttpClient.newHttpClient();

    @LocalManagementPort
    private int managementPort;

    @LocalServerPort
    private int serverPort;

    @Autowired
    private RunNotificationListener listener;

    @Autowired
    private JdbcClient jdbcClient;

    @Test
    void readinessIsUpOnceTheListenerIsListening() throws Exception {
        awaitListening();

        var response = get(managementPort, READINESS);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("{\"status\":\"UP\"}");
    }

    @Test
    void readinessIsDownWhileTheListenerIsStoppedAndUpAfterRestart() throws Exception {
        awaitListening();
        try {
            listener.stop();

            var down = get(managementPort, READINESS);

            assertThat(down.statusCode()).isEqualTo(503);
            assertThat(down.body()).isEqualTo("{\"status\":\"DOWN\"}");
        } finally {
            listener.start();
        }

        awaitReadiness(LISTEN_WAIT);
    }

    @Test
    void livenessStaysUpWhileTheListenerIsStopped() throws Exception {
        awaitListening();
        try {
            listener.stop();

            var response = get(managementPort, LIVENESS);

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo("{\"status\":\"UP\"}");
        } finally {
            listener.start();
        }
        awaitReadiness(LISTEN_WAIT);
    }

    @Test
    void readinessRecoversAfterTheListenerBackendIsTerminated() {
        awaitListening();

        jdbcClient.sql("SELECT pg_terminate_backend(pid) FROM pg_stat_activity "
                + "WHERE application_name = :name")
                .param("name", listener.applicationName())
                .query(Boolean.class)
                .list();

        awaitReadiness(RECONNECT_WAIT);
    }

    @Test
    void healthBodyHasNoComponentDetails() throws Exception {
        awaitListening();

        var response = get(managementPort, "/actuator/health");

        // Boot always lists the group names; they are fixed strings, not component names.
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body())
                .isEqualTo("{\"groups\":[\"liveness\",\"readiness\"],\"status\":\"UP\"}");
    }

    @Test
    void actuatorIsNotServedOnTheApiPort() throws Exception {
        var response = get(serverPort, "/actuator/health");

        assertThat(response.statusCode()).isEqualTo(404);
    }

    private void awaitListening() {
        Awaitility.await().atMost(LISTEN_WAIT).until(listener::isListening);
    }

    private void awaitReadiness(final Duration atMost) {
        Awaitility.await().atMost(atMost).until(() -> get(managementPort, READINESS)
                .statusCode() == 200);
    }

    private HttpResponse<String> get(final int port, final String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).build();

        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
