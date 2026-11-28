package dev.agentrunner.controlplane.shared.web.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import dev.agentrunner.controlplane.run.controller.RunController;
import dev.agentrunner.controlplane.run.service.RunService;

@WebMvcTest(RunController.class)
class CorsDisabledByDefaultTest {

    @Autowired
    private MockMvcTester mvc;

    @MockitoBean
    private RunService runService;

    @Test
    void withNoConfiguredOriginsNoCrossOriginPreflightSucceeds() {
        var result = mvc.options()
                .uri("/api/v1/runs")
                .header("Origin", "http://localhost:5173")
                .header("Access-Control-Request-Method", "POST");

        // No mapping means no CORS headers on the answer, which a browser refuses.
        assertThat(result).headers().doesNotContainHeader("Access-Control-Allow-Origin");
    }
}
