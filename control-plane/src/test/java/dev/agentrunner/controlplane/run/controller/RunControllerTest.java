package dev.agentrunner.controlplane.run.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import dev.agentrunner.controlplane.run.entity.Run;
import dev.agentrunner.controlplane.run.entity.RunCursor;
import dev.agentrunner.controlplane.run.entity.RunPage;
import dev.agentrunner.controlplane.run.entity.RunStatus;
import dev.agentrunner.controlplane.run.exception.IdempotencyKeyConflictException;
import dev.agentrunner.controlplane.run.exception.QueueFullException;
import dev.agentrunner.controlplane.run.exception.RunNotFoundException;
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

    @Test
    void gettingAMissingRunCarriesTheRunNotFoundType() {
        var runId = UUID.randomUUID();
        when(runService.getRunWithEvents(runId)).thenThrow(new RunNotFoundException(runId));

        assertThat(mvc.get().uri("/api/v1/runs/{runId}", runId))
                .hasStatus(HttpStatus.NOT_FOUND)
                .bodyJson()
                .extractingPath("$.type")
                .isEqualTo("urn:agent-runner:problem:run-not-found");
    }

    @Test
    void aReusedIdempotencyKeyCarriesTheIdempotencyKeyReusedType() {
        when(runService.createRun(TASK, "retry-key-1"))
                .thenThrow(new IdempotencyKeyConflictException());

        assertThat(mvc.post()
                .uri("/api/v1/runs")
                .header("Idempotency-Key", "retry-key-1")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"task\":\"%s\"}".formatted(TASK)))
                .bodyJson()
                .extractingPath("$.type")
                .isEqualTo("urn:agent-runner:problem:idempotency-key-reused");
    }

    @Test
    void aFullQueueCarriesTheQueueFullType() {
        when(runService.createRun(TASK, null))
                .thenThrow(new QueueFullException(1000, Duration.ofSeconds(5)));

        assertThat(mvc.post()
                .uri("/api/v1/runs")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"task\":\"%s\"}".formatted(TASK)))
                .bodyJson()
                .extractingPath("$.type")
                .isEqualTo("urn:agent-runner:problem:queue-full");
    }

    @Test
    void aMalformedIdempotencyKeyCarriesTheValidationFailedType() {
        assertThat(mvc.post()
                .uri("/api/v1/runs")
                .header("Idempotency-Key", "has a space")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"task\":\"%s\"}".formatted(TASK)))
                .bodyJson()
                .extractingPath("$.type")
                .isEqualTo("urn:agent-runner:problem:validation-failed");
    }

    @Test
    void listWithoutParametersUsesTheDefaultLimitAndReturnsItemsWithTheNextCursor() {
        var run = aRun();
        var next = new RunCursor(run.createdAt(), run.id());
        when(runService.listRuns(null, 20, null)).thenReturn(new RunPage(List.of(run), next));

        var result = mvc.get().uri("/api/v1/runs");

        assertThat(result)
                .hasStatus(HttpStatus.OK)
                .bodyJson()
                .extractingPath("$.items[0].id")
                .isEqualTo(run.id().toString());
        assertThat(result).bodyJson().extractingPath("$.nextCursor").isEqualTo(next.encode());
    }

    @Test
    void listOnTheLastPageReturnsANullNextCursor() {
        when(runService.listRuns(null, 20, null)).thenReturn(new RunPage(List.of(aRun()), null));

        assertThat(mvc.get().uri("/api/v1/runs"))
                .bodyJson()
                .extractingPath("$.nextCursor")
                .isNull();
    }

    @Test
    void listPassesTheLowercaseStatusTheLimitAndTheDecodedCursorToTheService() {
        var cursor = new RunCursor(Instant.parse("2026-01-02T03:04:05.123456Z"),
                UUID.randomUUID());
        when(runService.listRuns(RunStatus.RUNNING, 5, cursor))
                .thenReturn(new RunPage(List.of(), null));

        assertThat(mvc.get()
                .uri("/api/v1/runs?status=running&limit=5&cursor={cursor}", cursor.encode()))
                .hasStatus(HttpStatus.OK);
    }

    @Test
    void listWithAMalformedCursorReturnsBadRequestNamingTheCursor() {
        var result = mvc.get().uri("/api/v1/runs?cursor=not-a-cursor");

        assertThat(result)
                .hasStatus(HttpStatus.BAD_REQUEST)
                .hasContentType(MediaType.APPLICATION_PROBLEM_JSON)
                .bodyJson()
                .extractingPath("$.errors[0].field")
                .isEqualTo("cursor");
        assertThat(result)
                .bodyJson()
                .extractingPath("$.type")
                .isEqualTo("urn:agent-runner:problem:validation-failed");
    }

    @Test
    void listWithALimitAboveTheMaximumReturnsBadRequestNamingTheLimit() {
        assertThat(mvc.get().uri("/api/v1/runs?limit=101"))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .extractingPath("$.errors[0].field")
                .isEqualTo("limit");
    }

    @Test
    void listWithAZeroLimitReturnsBadRequest() {
        assertThat(mvc.get().uri("/api/v1/runs?limit=0")).hasStatus(HttpStatus.BAD_REQUEST);
    }

    @Test
    void listAcceptsTheAwaitingApprovalStatus() {
        when(runService.listRuns(RunStatus.AWAITING_APPROVAL, 20, null))
                .thenReturn(new RunPage(List.of(), null));

        assertThat(mvc.get().uri("/api/v1/runs?status=awaiting_approval&limit=20"))
                .hasStatus(HttpStatus.OK);
    }

    @Test
    void listWithAnUnknownStatusReturnsBadRequest() {
        assertThat(mvc.get().uri("/api/v1/runs?status=sleeping"))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .hasContentType(MediaType.APPLICATION_PROBLEM_JSON);
    }

    private Run aRun() {
        var now = Instant.now();

        return new Run(UUID.randomUUID(), TASK, RunStatus.QUEUED, null, 0, null, null, null, null, now,
                now);
    }
}
