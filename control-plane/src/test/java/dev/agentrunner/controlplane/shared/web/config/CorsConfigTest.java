package dev.agentrunner.controlplane.shared.web.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import dev.agentrunner.controlplane.auth.ApiKeyRegistry;
import dev.agentrunner.controlplane.auth.SecurityConfig;
import dev.agentrunner.controlplane.run.controller.RunController;
import dev.agentrunner.controlplane.run.controller.WorkerController;
import dev.agentrunner.controlplane.run.service.RunService;
import dev.agentrunner.controlplane.shared.web.handler.ProblemDetailsWriter;

// Preflights now pass through the security chain, so the chain is part of what is under test.
@WebMvcTest({ RunController.class, WorkerController.class })
@Import({ SecurityConfig.class, ApiKeyRegistry.class, ProblemDetailsWriter.class })
@TestPropertySource(properties = "agent-runner.cors.allowed-origins=http://localhost:5173")
class CorsConfigTest {

    private static final String ALLOWED_ORIGIN = "http://localhost:5173";
    private static final String OTHER_ORIGIN = "http://evil.example";

    @Autowired
    private MockMvcTester mvc;

    @MockitoBean
    private RunService runService;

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

    private MvcTestResult preflight(
            final String path, final String origin, final String method) {
        return mvc.options()
                .uri(path)
                .header("Origin", origin)
                .header("Access-Control-Request-Method", method)
                .exchange();
    }
}
