package dev.agentrunner.controlplane.shared.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient;

import dev.agentrunner.controlplane.run.dto.EvaluationRequest;
import dev.agentrunner.controlplane.run.dto.RunCompletionRequest;
import dev.agentrunner.controlplane.run.dto.RunResponse;
import dev.agentrunner.controlplane.run.entity.CompletionStatus;
import dev.agentrunner.controlplane.run.entity.RunPriority;
import dev.agentrunner.controlplane.run.repository.RunRepository;
import dev.agentrunner.controlplane.run.validation.TextLimits;
import dev.agentrunner.controlplane.support.PostgresContainerConfig;
import dev.agentrunner.controlplane.support.TestApiKeys;
import tools.jackson.databind.json.JsonMapper;

// The methods share one limiter (one cached context), so exactly one of them spends client tokens:
// every other run is seeded through the repository.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "agent-runner.rate-limit.submit-per-minute=3")
@AutoConfigureRestTestClient
@Import(PostgresContainerConfig.class)
class RequestLimitsIT {

    private static final String RUNS_PATH = "/api/v1/runs";
    private static final String WORKER_ID = "worker-1";
    private static final String CLAIMS_PATH = "/api/v1/workers/{workerId}/claims";
    private static final String COMPLETION_PATH =
            "/api/v1/workers/{workerId}/runs/{runId}/completion";
    private static final String RATE_LIMITED_TYPE = "urn:agent-runner:problem:rate-limited";
    private static final String TOO_LARGE_TYPE = "urn:agent-runner:problem:payload-too-large";
    private static final String LENGTH_REQUIRED_TYPE = "urn:agent-runner:problem:length-required";
    private static final String SUBMIT_BODY = "{\"task\":\"x\"}";
    private static final int SUBMITS_PER_MINUTE = 3;
    private static final int MAX_RETRY_AFTER_SECONDS = 20;
    private static final int OVER_LIMIT_BYTES = 1_048_577;
    // Jackson writes this control character as the six bytes \u0001, the widest a char can be.
    private static final char WIDEST_CHAR = '\u0001';

    @LocalServerPort
    private int port;

    @Autowired
    private RestTestClient restTestClient;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private RunRepository runRepository;

    @BeforeEach
    void truncateRuns() {
        jdbcClient.sql("TRUNCATE TABLE run_events, runs").update();
    }

    @Test
    void fourthSubmitIsLimitedPerClientNotForWorkers() {
        for (var i = 0; i < SUBMITS_PER_MINUTE; i++) {
            submit(TestApiKeys.clientAuthorization()).expectStatus().isCreated();
        }

        var refused = submit(TestApiKeys.clientAuthorization())
                .expectStatus().isEqualTo(429)
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)
                .expectBody()
                .jsonPath("$.type").isEqualTo(RATE_LIMITED_TYPE)
                .jsonPath("$.detail").isEqualTo("Too many submissions; retry later")
                .returnResult();
        var retryAfter = Integer.parseInt(
                refused.getResponseHeaders().getFirst(HttpHeaders.RETRY_AFTER));
        assertThat(retryAfter).isBetween(1, MAX_RETRY_AFTER_SECONDS);

        submit("Bearer " + TestApiKeys.LIMIT_CLIENT_KEY).expectStatus().isCreated();
        restTestClient.post()
                .uri(CLAIMS_PATH, WORKER_ID)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .exchange()
                .expectStatus().isOk();
    }

    @Test
    void oversizedBodyReturns413WithoutAKey() {
        restTestClient.post()
                .uri(RUNS_PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new byte[OVER_LIMIT_BYTES])
                .exchange()
                .expectStatus().isEqualTo(413)
                .expectBody()
                .jsonPath("$.type").isEqualTo(TOO_LARGE_TYPE)
                .jsonPath("$.detail").isEqualTo("Request body exceeds 1048576 bytes");
    }

    @Test
    void chunkedBodyReturns411() throws Exception {
        var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + RUNS_PATH))
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .POST(HttpRequest.BodyPublishers.ofInputStream(
                        () -> new ByteArrayInputStream("{}".getBytes(StandardCharsets.UTF_8))))
                .build();

        var response = client.send(request, HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(411);
        assertThat(JsonMapper.builder().build().readTree(response.body()).get("type").asString())
                .isEqualTo(LENGTH_REQUIRED_TYPE);
    }

    @Test
    void largestValidCompletionIsAccepted() {
        var runId = runRepository.createRun("x", RunPriority.NORMAL, List.of()).id();
        var claimed = restTestClient.post()
                .uri(CLAIMS_PATH, WORKER_ID)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .exchange()
                .expectStatus().isOk()
                .expectBody(RunResponse.class)
                .returnResult()
                .getResponseBody();
        var reasons = Collections.nCopies(TextLimits.MAX_REASONS,
                String.valueOf(WIDEST_CHAR).repeat(TextLimits.MAX_REASON_LENGTH));
        var completion = new RunCompletionRequest(claimed.attempt(), CompletionStatus.SUCCEEDED,
                String.valueOf(WIDEST_CHAR).repeat(TextLimits.MAX_MESSAGE_LENGTH),
                String.valueOf(WIDEST_CHAR).repeat(TextLimits.MAX_OUTPUT_LENGTH),
                new EvaluationRequest(true, 1.0, List.copyOf(reasons)));

        restTestClient.post()
                .uri(COMPLETION_PATH, WORKER_ID, runId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization(WORKER_ID))
                .body(completion)
                .exchange()
                .expectStatus().isOk();
    }

    private RestTestClient.ResponseSpec submit(final String authorization) {
        return restTestClient.post()
                .uri(RUNS_PATH)
                .header(HttpHeaders.AUTHORIZATION, authorization)
                .contentType(MediaType.APPLICATION_JSON)
                .body(SUBMIT_BODY)
                .exchange();
    }
}
