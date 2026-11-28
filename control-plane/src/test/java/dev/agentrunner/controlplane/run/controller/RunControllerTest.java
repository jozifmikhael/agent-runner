package dev.agentrunner.controlplane.run.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import dev.agentrunner.controlplane.run.entity.Run;
import dev.agentrunner.controlplane.run.entity.RunStatus;
import dev.agentrunner.controlplane.run.exception.IdempotencyKeyConflictException;
import dev.agentrunner.controlplane.run.exception.QueueFullException;
import dev.agentrunner.controlplane.run.service.RunService;
import dev.agentrunner.controlplane.run.service.RunSubmission;

@WebMvcTest(RunController.class)
class RunControllerTest {

    private static final String TASK = "do the thing";

    @Autowired
    private MockMvcTester mvc;

    @MockitoBean
    private RunService runService;

    @Test
    void malformedIdempotencyKeyHeaderReturnsBadRequestWithErrors() {
        assertThat(mvc.post()
                .uri("/api/v1/runs")
                .header("Idempotency-Key", "has a space")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"task\":\"%s\"}".formatted(TASK)))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .hasContentType(MediaType.APPLICATION_PROBLEM_JSON)
                .bodyJson()
                .extractingPath("$.errors[0].field")
                .isEqualTo("Idempotency-Key");
    }

    @Test
    void newIdempotencyKeyReturnsCreated() {
        var run = aRun();
        when(runService.createRun(TASK, "retry-key-1")).thenReturn(new RunSubmission(run, true));

        assertThat(mvc.post()
                .uri("/api/v1/runs")
                .header("Idempotency-Key", "retry-key-1")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"task\":\"%s\"}".formatted(TASK)))
                .hasStatus(HttpStatus.CREATED);
    }

    @Test
    void replayedIdempotencyKeyReturnsOk() {
        var run = aRun();
        when(runService.createRun(TASK, "retry-key-1")).thenReturn(new RunSubmission(run, false));

        assertThat(mvc.post()
                .uri("/api/v1/runs")
                .header("Idempotency-Key", "retry-key-1")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"task\":\"%s\"}".formatted(TASK)))
                .hasStatus(HttpStatus.OK);
    }

    @Test
    void sameKeyWithADifferentTaskReturnsUnprocessableEntity() {
        when(runService.createRun(TASK, "retry-key-1"))
                .thenThrow(new IdempotencyKeyConflictException());

        assertThat(mvc.post()
                .uri("/api/v1/runs")
                .header("Idempotency-Key", "retry-key-1")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"task\":\"%s\"}".formatted(TASK)))
                .hasStatus(HttpStatus.UNPROCESSABLE_CONTENT)
                .hasContentType(MediaType.APPLICATION_PROBLEM_JSON);
    }

    @Test
    void submittingToAFullQueueReturnsServiceUnavailableWithRetryAfter() {
        when(runService.createRun(TASK, null))
                .thenThrow(new QueueFullException(1000, Duration.ofSeconds(5)));

        assertThat(mvc.post()
                .uri("/api/v1/runs")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"task\":\"%s\"}".formatted(TASK)))
                .hasStatus(HttpStatus.SERVICE_UNAVAILABLE)
                .hasContentType(MediaType.APPLICATION_PROBLEM_JSON)
                .hasHeader("Retry-After", "5");
    }

    private Run aRun() {
        var now = Instant.now();

        return new Run(UUID.randomUUID(), TASK, RunStatus.QUEUED, null, 0, null, null, null, null, now,
                now);
    }
}
