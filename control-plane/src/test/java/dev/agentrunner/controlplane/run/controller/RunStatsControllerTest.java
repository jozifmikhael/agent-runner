package dev.agentrunner.controlplane.run.controller;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import dev.agentrunner.controlplane.run.service.RunStatsService;

@WebMvcTest(RunStatsController.class)
class RunStatsControllerTest {

    @Autowired
    private MockMvcTester mvc;

    @MockitoBean
    private RunStatsService runStatsService;

    @Test
    void statsHoursZeroReturnsBadRequest() {
        assertBadHours("0");
    }

    @Test
    void statsHours169ReturnsBadRequest() {
        assertBadHours("169");
    }

    @Test
    void statsHoursNotANumberReturnsBadRequest() {
        assertThat(mvc.get().uri("/api/v1/runs/stats?hours=day"))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .hasContentType(MediaType.APPLICATION_PROBLEM_JSON)
                .bodyJson()
                .extractingPath("$.type")
                .isEqualTo("urn:agent-runner:problem:validation-failed");
    }

    private void assertBadHours(final String hours) {
        assertThat(mvc.get().uri("/api/v1/runs/stats?hours={hours}", hours))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .hasContentType(MediaType.APPLICATION_PROBLEM_JSON)
                .bodyJson()
                .extractingPath("$.errors[0].field")
                .isEqualTo("hours");
    }
}
