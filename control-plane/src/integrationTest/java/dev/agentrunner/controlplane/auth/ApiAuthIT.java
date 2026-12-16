package dev.agentrunner.controlplane.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.test.web.servlet.client.RestTestClient.ResponseSpec;

import dev.agentrunner.controlplane.ControlplaneApplication;
import dev.agentrunner.controlplane.support.PostgresContainerConfig;
import dev.agentrunner.controlplane.support.TestApiKeys;

@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@Import(PostgresContainerConfig.class)
class ApiAuthIT {

    private static final String UNAUTHENTICATED_TYPE = "urn:agent-runner:problem:unauthenticated";
    private static final String FORBIDDEN_TYPE = "urn:agent-runner:problem:forbidden";
    private static final String CHALLENGE = "Bearer realm=\"agent-runner\"";
    private static final String CLAIMS_PATH = "/api/v1/workers/worker-1/claims";
    private static final String OTHER_WORKER_CLAIMS_PATH = "/api/v1/workers/worker-2/claims";
    private static final String RUNS_PATH = "/api/v1/runs";
    private static final String READINESS_PATH = "/actuator/health/readiness";
    private static final String API_DOCS_PATH = "/v3/api-docs";
    private static final String STARTED_LINE = "Started ControlplaneApplication";
    private static final String GENERATED_PASSWORD_LINE = "Using generated security password";
    private static final Duration READINESS_WAIT = Duration.ofSeconds(10);
    private static final int OVERLONG_HEADER_LENGTH = 300;
    private static final List<String> ALL_KEYS = List.of(TestApiKeys.CLIENT_KEY,
            TestApiKeys.LIMIT_CLIENT_KEY, TestApiKeys.CONTRACT_WORKER_KEY,
            TestApiKeys.E2E_WORKER_KEY, TestApiKeys.WORKER_1_KEY, TestApiKeys.WORKER_2_KEY);

    @LocalServerPort
    private int port;

    @LocalManagementPort
    private int managementPort;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private RestTestClient restTestClient;

    @Test
    void noKeyOnClientPathReturns401WithProblemAndChallenge() {
        post(RUNS_PATH, null, "{\"task\":\"x\"}")
                .expectStatus().isUnauthorized()
                .expectHeader().valueEquals(HttpHeaders.WWW_AUTHENTICATE, CHALLENGE)
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)
                .expectBody()
                .jsonPath("$.type").isEqualTo(UNAUTHENTICATED_TYPE)
                .jsonPath("$.title").isEqualTo("Unauthorized")
                .jsonPath("$.status").isEqualTo(401)
                .jsonPath("$.detail").isEqualTo("A valid API key is required")
                .jsonPath("$.instance").isEqualTo(RUNS_PATH);
    }

    @Test
    void noKeyOnWorkerPathReturns401() {
        post(CLAIMS_PATH, null, null)
                .expectStatus().isUnauthorized()
                .expectBody()
                .jsonPath("$.type").isEqualTo(UNAUTHENTICATED_TYPE);
    }

    @Test
    void unknownKeyReturns401() {
        post(CLAIMS_PATH, "Bearer ar_" + "x".repeat(43), null)
                .expectStatus().isUnauthorized()
                .expectBody()
                .jsonPath("$.type").isEqualTo(UNAUTHENTICATED_TYPE);
    }

    static Stream<String> malformedAuthorizationHeaders() {
        return Stream.of("Basic x", "Bearer", "Bearer  x",
                "Bearer ar_" + "A".repeat(OVERLONG_HEADER_LENGTH));
    }

    @ParameterizedTest
    @MethodSource("malformedAuthorizationHeaders")
    void malformedHeaderReturns401(final String authorization) {
        post(CLAIMS_PATH, authorization, null)
                .expectStatus().isUnauthorized()
                .expectBody()
                .jsonPath("$.type").isEqualTo(UNAUTHENTICATED_TYPE);
    }

    @Test
    void lowerCaseBearerSchemeIsAccepted() {
        var authorization = "bearer " + TestApiKeys.CLIENT_KEY;

        get(RUNS_PATH, authorization).expectStatus().isOk();
    }

    @Test
    void clientKeyOnWorkerPathReturns403() {
        post(CLAIMS_PATH, TestApiKeys.clientAuthorization(), null)
                .expectStatus().isForbidden()
                .expectBody()
                .jsonPath("$.type").isEqualTo(FORBIDDEN_TYPE)
                .jsonPath("$.detail").isEqualTo("This key may not call this endpoint");
    }

    @Test
    void workerKeyOnClientPathReturns403() {
        get(RUNS_PATH, TestApiKeys.workerAuthorization("worker-1"))
                .expectStatus().isForbidden()
                .expectBody()
                .jsonPath("$.type").isEqualTo(FORBIDDEN_TYPE);
    }

    @Test
    void workerKeyForOtherWorkerReturns403() {
        var body = post(OTHER_WORKER_CLAIMS_PATH, TestApiKeys.workerAuthorization("worker-1"), null)
                .expectStatus().isForbidden()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();

        assertThat(body).contains(FORBIDDEN_TYPE).doesNotContain("worker-1");
    }

    @Test
    void encodedWorkerIdNeverActsAsAnotherWorker() {
        var uri = URI.create("http://127.0.0.1:" + port + "/api/v1/workers/worker%2D1/claims");

        restTestClient.post()
                .uri(uri)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization("worker-2"))
                .exchange()
                .expectStatus().isForbidden()
                .expectBody()
                .jsonPath("$.type").isEqualTo(FORBIDDEN_TYPE);
    }

    @Test
    void noKeyAndInvalidBodyReturns401NotValidation() {
        post(RUNS_PATH, null, "{}")
                .expectStatus().isUnauthorized()
                .expectBody()
                .jsonPath("$.type").isEqualTo(UNAUTHENTICATED_TYPE);
    }

    @Test
    void workerKeyWithInvalidPathWorkerIdReturns403() {
        restTestClient.post()
                .uri(url("/api/v1/workers/{workerId}/claims"), "bad id!")
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization("worker-1"))
                .exchange()
                .expectStatus().isForbidden()
                .expectBody()
                .jsonPath("$.type").isEqualTo(FORBIDDEN_TYPE);
    }

    @Test
    void unknownApiPathWithKeyReturns403() {
        get("/api/v1/not-an-endpoint", TestApiKeys.clientAuthorization())
                .expectStatus().isForbidden()
                .expectBody()
                .jsonPath("$.type").isEqualTo(FORBIDDEN_TYPE);
    }

    @Test
    void unlistedNonApiPathReturns404() {
        get("/not-an-endpoint", null)
                .expectStatus().isNotFound()
                .expectBody().isEmpty();
    }

    @Test
    void semicolonInPathReturns400() {
        var uri = URI.create("http://127.0.0.1:" + port + "/api/v1/runs;x=1");

        restTestClient.get()
                .uri(uri)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isBadRequest();
    }

    @Test
    void actuatorAndApiDocsNeedNoKey() {
        // Readiness is 503 until the notification listener is up; a missing key would be 401.
        Awaitility.await().atMost(READINESS_WAIT).untilAsserted(() -> restTestClient.get()
                .uri(URI.create("http://127.0.0.1:" + managementPort + READINESS_PATH))
                .exchange()
                .expectStatus().isOk());

        get(API_DOCS_PATH, null).expectStatus().isOk();
    }

    @Test
    void noGeneratedPasswordKeyOrHashIsLogged(final CapturedOutput output) {
        jdbcClient.sql("TRUNCATE TABLE run_events, runs").update();
        var running = SpringApplication.from(ControlplaneApplication::main)
                .with(PostgresContainerConfig.class)
                .withAdditionalProfiles("test-keys")
                .run("--server.port=0", "--management.server.port=0");
        try {
            var secondPort = running.getApplicationContext().getEnvironment()
                    .getProperty("local.server.port");
            var client = RestTestClient.bindToServer()
                    .baseUrl("http://127.0.0.1:" + secondPort)
                    .build();
            client.get().uri(RUNS_PATH)
                    .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                    .exchange().expectStatus().isOk();
            client.post().uri(CLAIMS_PATH + "?waitSeconds=0")
                    .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization("worker-1"))
                    .exchange().expectStatus().isNoContent();
            client.get().uri(RUNS_PATH)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer ar_" + "x".repeat(43))
                    .exchange().expectStatus().isUnauthorized();
        } finally {
            running.getApplicationContext().close();
        }

        assertThat(output.getAll()).contains(STARTED_LINE).doesNotContain(GENERATED_PASSWORD_LINE);
        for (var key : ALL_KEYS) {
            assertThat(output.getAll()).doesNotContain(key).doesNotContain(ApiKeys.sha256Hex(key));
        }
    }

    private ResponseSpec get(final String path, final String authorization) {
        return restTestClient.get()
                .uri(url(path))
                .headers((headers) -> authorize(headers, authorization))
                .exchange();
    }

    private ResponseSpec post(final String path, final String authorization, final String body) {
        var request = restTestClient.post()
                .uri(url(path))
                .headers((headers) -> authorize(headers, authorization));
        if (body == null) {
            return request.exchange();
        }

        return request.contentType(MediaType.APPLICATION_JSON).body(body).exchange();
    }

    private static void authorize(final HttpHeaders headers, final String authorization) {
        if (authorization != null) {
            headers.set(HttpHeaders.AUTHORIZATION, authorization);
        }
    }

    private String url(final String path) {
        return "http://127.0.0.1:" + port + path;
    }
}
