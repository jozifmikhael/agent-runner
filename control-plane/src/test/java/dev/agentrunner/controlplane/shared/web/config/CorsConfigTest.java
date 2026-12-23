package dev.agentrunner.controlplane.shared.web.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import dev.agentrunner.controlplane.auth.ApiKeyRegistry;
import dev.agentrunner.controlplane.auth.SecurityConfig;
import dev.agentrunner.controlplane.run.controller.RunController;
import dev.agentrunner.controlplane.run.controller.WorkerController;
import dev.agentrunner.controlplane.run.entity.Run;
import dev.agentrunner.controlplane.run.entity.RunPriority;
import dev.agentrunner.controlplane.run.entity.RunStatus;
import dev.agentrunner.controlplane.run.service.RunService;
import dev.agentrunner.controlplane.run.service.RunSubmission;
import dev.agentrunner.controlplane.run.service.WorkerStatusService;
import dev.agentrunner.controlplane.shared.web.handler.ProblemDetailsWriter;
import dev.agentrunner.controlplane.shared.web.ratelimit.SubmitRateLimiter;
import dev.agentrunner.controlplane.support.TestApiKeys;

// Preflights now pass through the security chain, so the chain is part of what is under test.
@WebMvcTest({ RunController.class, WorkerController.class })
@Import({ SecurityConfig.class, ApiKeyRegistry.class, ProblemDetailsWriter.class,
        SubmitRateLimiter.class })
@TestPropertySource(properties = {
        "agent-runner.cors.allowed-origins=http://localhost:5173",
        "agent-runner.auth.clients[0].name=test-client",
        "agent-runner.auth.clients[0].sha256="
                + "c46a9782ce57837df44ca52e147267f143f3a3f9e256e2ad2039c37b46d6526e" })
class CorsConfigTest {

    private static final String ALLOWED_ORIGIN = "http://localhost:5173";
    private static final String OTHER_ORIGIN = "http://evil.example";

    @Autowired
    private MockMvcTester mvc;

    @MockitoBean
    private RunService runService;

    @MockitoBean
    private WorkerStatusService workerStatusService;

    @Test
    void preflightFromAnAllowedOriginSucceeds() {
        assertThat(preflight("/api/v1/runs", ALLOWED_ORIGIN, "POST"))
                .hasStatusOk()
                .hasHeader("Access-Control-Allow-Origin", ALLOWED_ORIGIN);
    }

    @Test
    void preflightFromAnAllowedOriginMayAskForTheIdempotencyKeyHeader() {
        var result = mvc.options()
                .uri("/api/v1/runs")
                .header("Origin", ALLOWED_ORIGIN)
                .header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "Idempotency-Key,Content-Type")
                .exchange();

        assertThat(result).hasStatusOk();
        assertThat(result.getResponse().getHeader("Access-Control-Allow-Headers"))
                .containsIgnoringCase("Idempotency-Key");
    }

    @Test
    void preflightAllowsTheAuthorizationHeader() {
        var result = mvc.options()
                .uri("/api/v1/runs")
                .header("Origin", ALLOWED_ORIGIN)
                .header("Access-Control-Request-Method", "GET")
                .header("Access-Control-Request-Headers", "Authorization")
                .exchange();

        assertThat(result).hasStatusOk();
        assertThat(result.getResponse().getHeader("Access-Control-Allow-Headers"))
                .containsIgnoringCase("Authorization");
    }

    @Test
    void preflightNeedsNoKey() {
        assertThat(preflight("/api/v1/runs", ALLOWED_ORIGIN, "POST"))
                .hasStatusOk()
                .hasHeader("Access-Control-Allow-Origin", ALLOWED_ORIGIN);
    }

    @Test
    void preflightFromAnotherOriginIsRefused() {
        assertThat(preflight("/api/v1/runs", OTHER_ORIGIN, "POST"))
                .hasStatus(HttpStatus.FORBIDDEN);
    }

    @Test
    void preflightForAMethodOutsideGetAndPostIsRefused() {
        assertThat(preflight("/api/v1/runs", ALLOWED_ORIGIN, "DELETE"))
                .hasStatus(HttpStatus.FORBIDDEN);
    }

    @Test
    void preflightToDeleteATemplateFromAnAllowedOriginSucceeds() {
        assertThat(preflight("/api/v1/runs/templates/" + UUID.randomUUID(), ALLOWED_ORIGIN,
                "DELETE"))
                .hasStatusOk()
                .hasHeader("Access-Control-Allow-Origin", ALLOWED_ORIGIN);
    }

    @Test
    void preflightOnTheStreamPathFromAnAllowedOriginSucceeds() {
        assertThat(preflight("/api/v1/runs/stream", ALLOWED_ORIGIN, "GET"))
                .hasStatusOk()
                .hasHeader("Access-Control-Allow-Origin", ALLOWED_ORIGIN);
    }

    @Test
    void workerPathsAreNeverOpenToABrowserOrigin() {
        // Unmapped paths answer a preflight without any CORS header, which a browser refuses.
        assertThat(preflight("/api/v1/workers/worker-1/claims", ALLOWED_ORIGIN, "POST"))
                .headers()
                .doesNotContainHeader("Access-Control-Allow-Origin");
    }

    @Test
    void crossOriginPostWithAValidClientKeyIsRefused() {
        var result = mvc.post()
                .uri("/api/v1/runs")
                .header("Origin", OTHER_ORIGIN)
                .header("Authorization", TestApiKeys.clientAuthorization())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"task\":\"x\"}")
                .exchange();

        assertThat(result).hasStatus(HttpStatus.FORBIDDEN);
        assertThat(result).body().asString().isEqualTo("Invalid CORS request");
    }

    @Test
    void crossOriginCancelWithAValidClientKeyIsRefused() {
        var runId = UUID.randomUUID();
        when(runService.cancel(any(), any())).thenReturn(cancelledRun(runId));

        var result = mvc.post()
                .uri("/api/v1/runs/{runId}/cancel", runId)
                .header("Origin", OTHER_ORIGIN)
                .header("Authorization", TestApiKeys.clientAuthorization())
                .exchange();

        assertThat(result).hasStatus(HttpStatus.FORBIDDEN);
        assertThat(result).body().asString().isEqualTo("Invalid CORS request");
    }

    @Test
    void crossOriginRetryWithAValidClientKeyIsRefused() {
        var runId = UUID.randomUUID();
        when(runService.retry(any(), any()))
                .thenReturn(new RunSubmission(cancelledRun(runId), true));

        var result = mvc.post()
                .uri("/api/v1/runs/{runId}/retry", runId)
                .header("Origin", OTHER_ORIGIN)
                .header("Authorization", TestApiKeys.clientAuthorization())
                .exchange();

        assertThat(result).hasStatus(HttpStatus.FORBIDDEN);
        assertThat(result).body().asString().isEqualTo("Invalid CORS request");
    }

    private static Run cancelledRun(final UUID runId) {
        var now = Instant.now();

        return new Run(runId, "x", RunStatus.CANCELLED, null, 0, null, null, null, now, now, now,
                RunPriority.NORMAL, List.of(), null);
    }

    private MvcTestResult preflight(
            final String path, final String origin, final String method) {
        return mvc.options()
                .uri(path)
                .header("Origin", origin)
                .header("Access-Control-Request-Method", method)
                .exchange();
    }
}
