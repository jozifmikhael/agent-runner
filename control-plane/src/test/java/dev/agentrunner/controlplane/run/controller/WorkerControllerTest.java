package dev.agentrunner.controlplane.run.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import dev.agentrunner.controlplane.run.entity.CompletionStatus;
import dev.agentrunner.controlplane.run.entity.Evaluation;
import dev.agentrunner.controlplane.run.entity.NewStageEvent;
import dev.agentrunner.controlplane.run.entity.Run;
import dev.agentrunner.controlplane.run.entity.RunPriority;
import dev.agentrunner.controlplane.run.entity.RunEvent;
import dev.agentrunner.controlplane.run.entity.RunEventKind;
import dev.agentrunner.controlplane.run.entity.RunStage;
import dev.agentrunner.controlplane.run.entity.WorkerEventKind;
import dev.agentrunner.controlplane.run.entity.RunStatus;
import dev.agentrunner.controlplane.run.exception.RunNotFoundException;
import dev.agentrunner.controlplane.run.exception.RunNotHeldException;
import dev.agentrunner.controlplane.run.service.RunService;

@WebMvcTest(WorkerController.class)
class WorkerControllerTest {

    private static final String WORKER_ID = "worker-1";
    private static final UUID RUN_ID = UUID.randomUUID();
    private static final String EVENTS_URI = "/api/v1/workers/{workerId}/runs/{runId}/events";
    private static final String COMPLETION_URI =
            "/api/v1/workers/{workerId}/runs/{runId}/completion";
    private static final String PASSING_EVALUATION =
            "{\"passed\":true,\"score\":1,\"reasons\":[]}";
    private static final String USAGE =
            "{\"model\":\"m\",\"inputTokens\":1,\"outputTokens\":2,"
                    + "\"cacheReadInputTokens\":3,\"cacheCreationInputTokens\":4}";

    @Autowired
    private MockMvcTester mvc;

    @MockitoBean
    private RunService runService;

    @Test
    void invalidWorkerIdInPathReturnsBadRequestWithErrors() {
        assertThat(mvc.post().uri("/api/v1/workers/{workerId}/claims", "bad worker!"))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .hasContentType(MediaType.APPLICATION_PROBLEM_JSON)
                .bodyJson()
                .extractingPath("$.errors[0].field")
                .isEqualTo("workerId");
    }

    @Test
    void waitSecondsAboveTheMaximumReturnsBadRequestNamingTheParameter() {
        assertThat(mvc.post().uri("/api/v1/workers/{workerId}/claims?waitSeconds=31", WORKER_ID))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .hasContentType(MediaType.APPLICATION_PROBLEM_JSON)
                .bodyJson()
                .extractingPath("$.errors[0].field")
                .isEqualTo("waitSeconds");
    }

    @Test
    void negativeWaitSecondsReturnsBadRequest() {
        assertThat(mvc.post().uri("/api/v1/workers/{workerId}/claims?waitSeconds=-1", WORKER_ID))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .hasContentType(MediaType.APPLICATION_PROBLEM_JSON);
    }

    @Test
    void nonNumericWaitSecondsReturnsBadRequest() {
        assertThat(mvc.post().uri("/api/v1/workers/{workerId}/claims?waitSeconds=soon", WORKER_ID))
                .hasStatus(HttpStatus.BAD_REQUEST);
    }

    @Test
    void shortPollWithNoRunReturnsNoContentWithRetryAfter() {
        when(runService.claimNext(WORKER_ID, Duration.ZERO)).thenReturn(Optional.empty());

        assertThat(mvc.post().uri("/api/v1/workers/{workerId}/claims", WORKER_ID))
                .hasStatus(HttpStatus.NO_CONTENT)
                .hasHeader("Retry-After", "2");
    }

    @Test
    void longPollWithNoRunReturnsNoContentWithoutRetryAfter() {
        when(runService.claimNext(WORKER_ID, Duration.ofSeconds(30))).thenReturn(Optional.empty());

        assertThat(mvc.post().uri("/api/v1/workers/{workerId}/claims?waitSeconds=30", WORKER_ID))
                .hasStatus(HttpStatus.NO_CONTENT)
                .headers()
                .doesNotContainHeader("Retry-After");
    }

    @Test
    void longPollPassesTheWaitToTheServiceAndReturnsTheClaimedRun() {
        var now = Instant.now();
        var run = new Run(RUN_ID, "task", RunStatus.RUNNING, null, 1, WORKER_ID, now, now, null,
                now, now, RunPriority.NORMAL, List.of(), null);
        when(runService.claimNext(WORKER_ID, Duration.ofSeconds(10)))
                .thenReturn(Optional.of(run));

        assertThat(mvc.post().uri("/api/v1/workers/{workerId}/claims?waitSeconds=10", WORKER_ID))
                .hasStatus(HttpStatus.OK)
                .bodyJson()
                .extractingPath("$.id")
                .isEqualTo(RUN_ID.toString());
    }

    @Test
    void completionWithAnInvalidStatusReturnsBadRequest() {
        assertThat(mvc.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/completion", WORKER_ID, RUN_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"attempt\":1,\"status\":\"queued\"}"))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .hasContentType(MediaType.APPLICATION_PROBLEM_JSON);
    }

    @Test
    void completingARunNotHeldByTheWorkerReturnsConflict() {
        when(runService.complete(RUN_ID, WORKER_ID, 1, CompletionStatus.SUCCEEDED, null, null,
                new Evaluation(true, new BigDecimal("1.000"), List.of())))
                .thenThrow(new RunNotHeldException(RUN_ID, WORKER_ID));

        assertThat(mvc.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/completion", WORKER_ID, RUN_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content(succeededBody(PASSING_EVALUATION)))
                .hasStatus(HttpStatus.CONFLICT)
                .hasContentType(MediaType.APPLICATION_PROBLEM_JSON);
    }

    @Test
    void completionWithMissingAttemptReturnsBadRequest() {
        assertThat(mvc.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/completion", WORKER_ID, RUN_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"succeeded\"}"))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .hasContentType(MediaType.APPLICATION_PROBLEM_JSON);
    }

    @Test
    void heartbeatWithMissingAttemptReturnsBadRequest() {
        assertThat(mvc.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/heartbeat", WORKER_ID, RUN_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .hasContentType(MediaType.APPLICATION_PROBLEM_JSON)
                .bodyJson()
                .extractingPath("$.errors[0].field")
                .isEqualTo("attempt");
    }

    @Test
    void heartbeatWithZeroAttemptReturnsBadRequest() {
        assertThat(mvc.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/heartbeat", WORKER_ID, RUN_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"attempt\":0}"))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .hasContentType(MediaType.APPLICATION_PROBLEM_JSON)
                .bodyJson()
                .extractingPath("$.errors[0].field")
                .isEqualTo("attempt");
    }

    @Test
    void aRunNotHeldProblemCarriesTheRunNotHeldType() {
        when(runService.complete(RUN_ID, WORKER_ID, 1, CompletionStatus.SUCCEEDED, null, null,
                new Evaluation(true, new BigDecimal("1.000"), List.of())))
                .thenThrow(new RunNotHeldException(RUN_ID, WORKER_ID));

        assertThat(mvc.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/completion", WORKER_ID, RUN_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content(succeededBody(PASSING_EVALUATION)))
                .bodyJson()
                .extractingPath("$.type")
                .isEqualTo("urn:agent-runner:problem:run-not-held");
    }

    @Test
    void aRunNotFoundProblemOnTheWorkerPathCarriesTheRunNotFoundType() {
        when(runService.heartbeat(RUN_ID, WORKER_ID, 1))
                .thenThrow(new RunNotFoundException(RUN_ID));

        assertThat(mvc.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/heartbeat", WORKER_ID, RUN_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"attempt\":1}"))
                .bodyJson()
                .extractingPath("$.type")
                .isEqualTo("urn:agent-runner:problem:run-not-found");
    }

    @Test
    void anUnexpectedErrorProblemCarriesTheInternalErrorType() {
        when(runService.claimNext(WORKER_ID, Duration.ZERO))
                .thenThrow(new RuntimeException("boom"));

        assertThat(mvc.post().uri("/api/v1/workers/{workerId}/claims", WORKER_ID))
                .bodyJson()
                .extractingPath("$.type")
                .isEqualTo("urn:agent-runner:problem:internal-error");
    }

    @Test
    void aPathVariableViolationCarriesTheValidationFailedType() {
        assertThat(mvc.post().uri("/api/v1/workers/{workerId}/claims", "bad worker!"))
                .bodyJson()
                .extractingPath("$.type")
                .isEqualTo("urn:agent-runner:problem:validation-failed");
    }

    @Test
    void aBodyFieldViolationCarriesTheValidationFailedType() {
        assertThat(mvc.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/heartbeat", WORKER_ID, RUN_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
                .bodyJson()
                .extractingPath("$.type")
                .isEqualTo("urn:agent-runner:problem:validation-failed");
    }

    @Test
    void anUnreadableBodyCarriesTheValidationFailedType() {
        assertThat(mvc.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/heartbeat", WORKER_ID, RUN_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{not json"))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .extractingPath("$.type")
                .isEqualTo("urn:agent-runner:problem:validation-failed");
    }

    @Test
    void unexpectedExceptionReturnsServerErrorWithNoExceptionDetails() {
        when(runService.claimNext(WORKER_ID, Duration.ZERO))
                .thenThrow(new RuntimeException("jdbc:postgresql://secret-host/agent_runner"));

        assertThat(mvc.post().uri("/api/v1/workers/{workerId}/claims", WORKER_ID))
                .hasStatus(HttpStatus.INTERNAL_SERVER_ERROR)
                .hasContentType(MediaType.APPLICATION_PROBLEM_JSON)
                .bodyText()
                .doesNotContain("RuntimeException")
                .doesNotContain("secret-host");
    }

    private MockMvcTester.MockMvcRequestBuilder postEvent(final String body) {
        return mvc.post()
                .uri(EVENTS_URI, WORKER_ID, RUN_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
    }

    private void assertEventRejected(final String body, final String field) {
        assertThat(postEvent(body))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .hasContentType(MediaType.APPLICATION_PROBLEM_JSON)
                .bodyJson()
                .extractingPath("$.errors[0].field")
                .isEqualTo(field);
    }

    @Test
    void eventKindOtherThanTheWorkerKindsReturnsBadRequest() {
        assertThat(postEvent("{\"attempt\":1,\"stage\":\"plan\",\"kind\":\"lease_expired\"}"))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .hasContentType(MediaType.APPLICATION_PROBLEM_JSON)
                .bodyJson()
                .extractingPath("$.type")
                .isEqualTo("urn:agent-runner:problem:validation-failed");
    }

    @Test
    void eventWithoutKindIsRecordedAsStageStarted() {
        var captor = ArgumentCaptor.forClass(NewStageEvent.class);
        when(runService.recordEvent(eq(RUN_ID), eq(WORKER_ID), eq(1), captor.capture()))
                .thenReturn(new RunEvent(1, RUN_ID, RunEventKind.STAGE_STARTED, RunStage.PLAN,
                        null, null, null, null, null, null, null, null, null, Instant.now()));

        assertThat(postEvent("{\"attempt\":1,\"stage\":\"plan\"}"))
                .hasStatus(HttpStatus.CREATED);
        assertThat(captor.getValue().kind()).isEqualTo(WorkerEventKind.STAGE_STARTED);
    }

    @Test
    void outputOnAStageStartedEventReturnsBadRequestNamingTheField() {
        assertEventRejected("{\"attempt\":1,\"stage\":\"plan\",\"output\":\"x\"}",
                "outputOnlyOnStageCompleted");
    }

    @Test
    void usageOnAStageStartedEventReturnsBadRequestNamingTheField() {
        assertEventRejected("{\"attempt\":1,\"stage\":\"plan\",\"usage\":" + USAGE + "}",
                "usageOnlyOnStageCompleted");
    }

    @Test
    void usageWithoutOutputTokensReturnsBadRequest() {
        assertEventRejected("{\"attempt\":1,\"stage\":\"plan\",\"kind\":\"stage_completed\","
                + "\"usage\":{\"model\":\"m\",\"inputTokens\":1,"
                + "\"cacheReadInputTokens\":0,\"cacheCreationInputTokens\":0}}", "usage.outputTokens");
    }

    @Test
    void negativeTokenCountReturnsBadRequest() {
        assertEventRejected("{\"attempt\":1,\"stage\":\"plan\",\"kind\":\"stage_completed\","
                + "\"usage\":{\"model\":\"m\",\"inputTokens\":-1,\"outputTokens\":0,"
                + "\"cacheReadInputTokens\":0,\"cacheCreationInputTokens\":0}}", "usage.inputTokens");
    }

    @Test
    void outputOfExactlyTheLimitIsAccepted() {
        when(runService.recordEvent(eq(RUN_ID), eq(WORKER_ID), eq(1), any()))
                .thenReturn(new RunEvent(1, RUN_ID, RunEventKind.STAGE_COMPLETED, RunStage.PLAN,
                        null, null, null, null, null, null, null, null, null, Instant.now()));
        var output = "a".repeat(100_000);

        assertThat(postEvent("{\"attempt\":1,\"stage\":\"plan\",\"kind\":\"stage_completed\","
                + "\"output\":\"" + output + "\"}")).hasStatus(HttpStatus.CREATED);
    }

    @Test
    void outputOneOverTheLimitReturnsBadRequest() {
        var output = "a".repeat(100_001);

        assertEventRejected("{\"attempt\":1,\"stage\":\"plan\",\"kind\":\"stage_completed\","
                + "\"output\":\"" + output + "\"}", "output");
    }

    @Test
    void outputContainingNulReturnsBadRequestNotServerError() {
        assertEventRejected("{\"attempt\":1,\"stage\":\"plan\",\"kind\":\"stage_completed\","
                + "\"output\":\"a\\u0000b\"}", "output");
    }

    @Test
    void eventMessageContainingNulReturnsBadRequest() {
        assertEventRejected("{\"attempt\":1,\"stage\":\"plan\",\"message\":\"a\\u0000b\"}",
                "message");
    }

    @Test
    void oversizeResultReturnsBadRequest() {
        var result = "a".repeat(100_001);

        assertThat(mvc.post()
                .uri(COMPLETION_URI, WORKER_ID, RUN_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"attempt\":1,\"status\":\"failed\",\"result\":\"" + result + "\"}"))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .extractingPath("$.errors[0].field")
                .isEqualTo("result");
    }

    @Test
    void completionMessageContainingNulReturnsBadRequest() {
        assertThat(mvc.post()
                .uri(COMPLETION_URI, WORKER_ID, RUN_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"attempt\":1,\"status\":\"failed\",\"message\":\"a\\u0000\"}"))
                .hasStatus(HttpStatus.BAD_REQUEST);
    }

    @Test
    void usageModelContainingNulReturnsBadRequest() {
        assertEventRejected("{\"attempt\":1,\"stage\":\"plan\",\"kind\":\"stage_completed\","
                + "\"usage\":{\"model\":\"a\\u0000b\",\"inputTokens\":1,\"outputTokens\":0,"
                + "\"cacheReadInputTokens\":0,\"cacheCreationInputTokens\":0}}", "usage.model");
    }

    @Test
    void succeededWithoutEvaluationReturnsBadRequest() {
        assertCompletionRejected("{\"attempt\":1,\"status\":\"succeeded\"}",
                "evaluationPresentOnSucceeded");
    }

    @Test
    void succeededWithNullEvaluationReturnsBadRequest() {
        assertCompletionRejected("{\"attempt\":1,\"status\":\"succeeded\",\"evaluation\":null}",
                "evaluationPresentOnSucceeded");
    }

    @Test
    void failedWithEvaluationReturnsBadRequest() {
        assertCompletionRejected("{\"attempt\":1,\"status\":\"failed\",\"evaluation\":"
                + PASSING_EVALUATION + "}", "evaluationOnlyOnSucceeded");
    }

    @Test
    void aMissingStatusReportsOnlyTheStatus() {
        assertThat(mvc.post()
                .uri(COMPLETION_URI, WORKER_ID, RUN_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"attempt\":1}"))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .extractingPath("$.errors.length()")
                .isEqualTo(1);
    }

    @Test
    void scoreAboveOneReturnsBadRequest() {
        assertCompletionRejected(succeededBody("{\"passed\":true,\"score\":1.5,\"reasons\":[]}"),
                "evaluation.score");
    }

    @Test
    void negativeScoreReturnsBadRequest() {
        assertCompletionRejected(succeededBody("{\"passed\":true,\"score\":-0.1,\"reasons\":[]}"),
                "evaluation.score");
    }

    @Test
    void overflowingScoreLiteralReturnsBadRequest() {
        assertCompletionRejected(succeededBody("{\"passed\":true,\"score\":1e999,\"reasons\":[]}"),
                "evaluation.score");
    }

    @Test
    void nanScoreAsAStringReturnsBadRequest() {
        assertCompletionRejected(
                succeededBody("{\"passed\":true,\"score\":\"NaN\",\"reasons\":[]}"),
                "evaluation.score");
    }

    @Test
    void elevenReasonsReturnsBadRequest() {
        var reasons = String.join(",", Collections.nCopies(11, "\"x\""));

        assertCompletionRejected(
                succeededBody("{\"passed\":true,\"score\":1,\"reasons\":[" + reasons + "]}"),
                "evaluation.reasons");
    }

    @Test
    void reasonOverFiveHundredCharactersReturnsBadRequest() {
        var reason = "a".repeat(501);

        assertCompletionRejected(succeededBody(
                "{\"passed\":true,\"score\":1,\"reasons\":[\"" + reason + "\"]}"),
                "evaluation.reasons[0]");
    }

    @Test
    void reasonWithNulReturnsBadRequest() {
        assertCompletionRejected(
                succeededBody("{\"passed\":true,\"score\":1,\"reasons\":[\"a\\u0000\"]}"),
                "evaluation.reasons[0]");
    }

    @Test
    void nullReasonReturnsBadRequest() {
        assertCompletionRejected(
                succeededBody("{\"passed\":true,\"score\":1,\"reasons\":[null]}"),
                "evaluation.reasons[0]");
    }

    @Test
    void missingPassedReturnsBadRequest() {
        assertCompletionRejected(succeededBody("{\"score\":1,\"reasons\":[]}"),
                "evaluation.passed");
    }

    @Test
    void heldCompletionReturnsOkWithAwaitingApproval() {
        var held = new Run(RUN_ID, "task", RunStatus.AWAITING_APPROVAL, null, 1, WORKER_ID,
                Instant.now(), null, null, Instant.now(), Instant.now(), RunPriority.NORMAL,
                List.of(), null);
        when(runService.complete(eq(RUN_ID), eq(WORKER_ID), eq(1), eq(CompletionStatus.SUCCEEDED),
                any(), any(), any())).thenReturn(held);

        assertThat(mvc.post()
                .uri(COMPLETION_URI, WORKER_ID, RUN_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content(succeededBody("{\"passed\":false,\"score\":0.2,\"reasons\":[\"x\"]}")))
                .hasStatus(HttpStatus.OK)
                .bodyJson()
                .extractingPath("$.status")
                .isEqualTo("awaiting_approval");
    }

    @Test
    void completionPassesTheRoundedEvaluationToTheService() {
        var held = new Run(RUN_ID, "task", RunStatus.AWAITING_APPROVAL, null, 1, WORKER_ID,
                Instant.now(), null, null, Instant.now(), Instant.now(), RunPriority.NORMAL,
                List.of(), null);
        var expected = new Evaluation(false, new BigDecimal("0.800"), List.of("x"));
        when(runService.complete(RUN_ID, WORKER_ID, 1, CompletionStatus.SUCCEEDED, null, null,
                expected)).thenReturn(held);

        assertThat(mvc.post()
                .uri(COMPLETION_URI, WORKER_ID, RUN_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content(succeededBody(
                        "{\"passed\":false,\"score\":0.7995,\"reasons\":[\"x\"]}")))
                .hasStatus(HttpStatus.OK);
    }

    // A BigDecimal binding of this literal would hang or throw in rounding; a double reads 0.0.
    @Test
    @Timeout(10)
    void aScoreLiteralWithAHugeNegativeExponentRoundsToZero() {
        var held = new Run(RUN_ID, "task", RunStatus.AWAITING_APPROVAL, null, 1, WORKER_ID,
                Instant.now(), null, null, Instant.now(), Instant.now(), RunPriority.NORMAL,
                List.of(), null);
        var expected = new Evaluation(true, new BigDecimal("0.000"), List.of());
        when(runService.complete(RUN_ID, WORKER_ID, 1, CompletionStatus.SUCCEEDED, null, null,
                expected)).thenReturn(held);

        assertThat(mvc.post()
                .uri(COMPLETION_URI, WORKER_ID, RUN_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content(succeededBody("{\"passed\":true,\"score\":1e-999999999,\"reasons\":[]}")))
                .hasStatus(HttpStatus.OK);
    }

    private static String succeededBody(final String evaluation) {
        return "{\"attempt\":1,\"status\":\"succeeded\",\"evaluation\":" + evaluation + "}";
    }

    private void assertCompletionRejected(final String body, final String field) {
        assertThat(mvc.post()
                .uri(COMPLETION_URI, WORKER_ID, RUN_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .extractingPath("$.errors[0].field")
                .isEqualTo(field);
    }
}
