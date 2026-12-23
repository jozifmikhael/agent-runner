package dev.agentrunner.controlplane.run.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import dev.agentrunner.controlplane.run.entity.Decision;
import dev.agentrunner.controlplane.run.entity.Run;
import dev.agentrunner.controlplane.run.entity.RunPriority;
import dev.agentrunner.controlplane.run.entity.RunCursor;
import dev.agentrunner.controlplane.run.entity.RunPage;
import dev.agentrunner.controlplane.run.entity.RunStatus;
import dev.agentrunner.controlplane.run.exception.IdempotencyKeyConflictException;
import dev.agentrunner.controlplane.run.exception.QueueFullException;
import dev.agentrunner.controlplane.run.exception.RunNotAwaitingApprovalException;
import dev.agentrunner.controlplane.run.exception.RunNotCancellableException;
import dev.agentrunner.controlplane.run.exception.RunNotFinishedException;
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
        when(runService.createRun(TASK, RunPriority.NORMAL, List.of(), "retry-key-1"))
                .thenReturn(new RunSubmission(run, true));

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
        when(runService.createRun(TASK, RunPriority.NORMAL, List.of(), "retry-key-1"))
                .thenReturn(new RunSubmission(run, false));

        assertThat(mvc.post()
                .uri("/api/v1/runs")
                .header("Idempotency-Key", "retry-key-1")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"task\":\"%s\"}".formatted(TASK)))
                .hasStatus(HttpStatus.OK);
    }

    @Test
    void sameKeyWithADifferentTaskReturnsUnprocessableEntity() {
        when(runService.createRun(TASK, RunPriority.NORMAL, List.of(), "retry-key-1"))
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
        when(runService.createRun(TASK, RunPriority.NORMAL, List.of(), null))
                .thenThrow(new QueueFullException(1000, Duration.ofSeconds(5)));

        assertThat(mvc.post()
                .uri("/api/v1/runs")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"task\":\"%s\"}".formatted(TASK)))
                .hasStatus(HttpStatus.SERVICE_UNAVAILABLE)
                .hasContentType(MediaType.APPLICATION_PROBLEM_JSON)
                .hasHeader("Retry-After", "5");
    }

    @ParameterizedTest
    @MethodSource("invalidTags")
    void invalidTagReturnsBadRequest(final String tag) {
        assertInvalidRunField("{\"task\":\"t\",\"tags\":[\"%s\"]}".formatted(tag), "tags[0]");
    }

    // Each is already JSON-escaped.
    private static Stream<String> invalidTags() {
        return Stream.of("a/", "a:", "a`", "a{", "a,", "a.", "aB", "-a", "", "a".repeat(33),
                "a\\n", "é");
    }

    @Test
    void elevenTagsReturnBadRequest() {
        var tags = IntStream.rangeClosed(0, 10)
                .mapToObj((i) -> "\"t" + i + "\"")
                .collect(Collectors.joining(","));

        assertInvalidRunField("{\"task\":\"t\",\"tags\":[%s]}".formatted(tags), "tags");
    }

    @Test
    void duplicateTagsReturnBadRequest() {
        assertInvalidRunField("{\"task\":\"t\",\"tags\":[\"a\",\"a\"]}", "tags");
    }

    @Test
    void nullTagReturnsBadRequest() {
        assertInvalidRunField("{\"task\":\"t\",\"tags\":[\"a\",null]}", "tags[1]");
    }

    @Test
    void numericPriorityReturnsBadRequest() {
        assertUnreadableRun("{\"task\":\"t\",\"priority\":2}");
    }

    @Test
    void quotedIndexPriorityReturnsBadRequest() {
        assertUnreadableRun("{\"task\":\"t\",\"priority\":\"2\"}");
    }

    @Test
    void constantNamePriorityReturnsBadRequest() {
        assertUnreadableRun("{\"task\":\"t\",\"priority\":\"HIGH\"}");
    }

    @Test
    void malformedTagFilterReturnsBadRequest() {
        assertInvalidListParameter("/api/v1/runs?tag=Bad", "tag");
    }

    @Test
    void emptyTagFilterReturnsBadRequest() {
        assertInvalidListParameter("/api/v1/runs?tag=", "tag");
    }

    @Test
    void searchLongerThan100ReturnsBadRequest() {
        assertInvalidListParameter("/api/v1/runs?q=" + "a".repeat(101), "q");
    }

    @Test
    void emptySearchReturnsBadRequest() {
        assertInvalidListParameter("/api/v1/runs?q=", "q");
    }

    @Test
    void searchWithNulReturnsBadRequest() {
        var result = mvc.get().uri("/api/v1/runs").param("q", "a\u0000b").exchange();

        assertThat(result).hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .extractingPath("$.errors[0].field")
                .isEqualTo("q");
        verify(runService, never()).listRuns(any(), any(), any(), anyInt(), any());
    }

    @Test
    void listPassesTheTagAndTheSearchToTheService() {
        when(runService.listRuns(null, "blue", "pars", 20, null))
                .thenReturn(new RunPage(List.of(), null));

        assertThat(mvc.get().uri("/api/v1/runs?tag=blue&q=pars")).hasStatus(HttpStatus.OK);
    }

    @Test
    void createRunPassesThePriorityAndTagsInRequestOrderToTheService() {
        when(runService.createRun(TASK, RunPriority.HIGH, List.of("b", "a"), null))
                .thenReturn(new RunSubmission(aRun(), true));

        assertThat(mvc.post()
                .uri("/api/v1/runs")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"task\":\"%s\",\"priority\":\"high\",\"tags\":[\"b\",\"a\"]}"
                        .formatted(TASK)))
                .hasStatus(HttpStatus.CREATED);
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
        when(runService.createRun(TASK, RunPriority.NORMAL, List.of(), "retry-key-1"))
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
        when(runService.createRun(TASK, RunPriority.NORMAL, List.of(), null))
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
        when(runService.listRuns(null, null, null, 20, null))
                .thenReturn(new RunPage(List.of(run), next));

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
        when(runService.listRuns(null, null, null, 20, null))
                .thenReturn(new RunPage(List.of(aRun()), null));

        assertThat(mvc.get().uri("/api/v1/runs"))
                .bodyJson()
                .extractingPath("$.nextCursor")
                .isNull();
    }

    @Test
    void listPassesTheLowercaseStatusTheLimitAndTheDecodedCursorToTheService() {
        var cursor = new RunCursor(Instant.parse("2026-01-02T03:04:05.123456Z"),
                UUID.randomUUID());
        when(runService.listRuns(RunStatus.RUNNING, null, null, 5, cursor))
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
        when(runService.listRuns(RunStatus.AWAITING_APPROVAL, null, null, 20, null))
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

    @Test
    void approveReturnsOkWithTheSucceededRun() {
        var runId = UUID.randomUUID();
        when(runService.decide(runId, Decision.APPROVED, "alice", "ship it"))
                .thenReturn(aRunWithStatus(runId, RunStatus.SUCCEEDED));

        assertThat(postDecision(runId,
                "{\"decision\":\"approved\",\"reviewer\":\"alice\",\"comment\":\"ship it\"}"))
                .hasStatus(HttpStatus.OK)
                .bodyJson()
                .extractingPath("$.status")
                .isEqualTo("succeeded");
    }

    @Test
    void rejectReturnsOkWithTheFailedRun() {
        var runId = UUID.randomUUID();
        when(runService.decide(runId, Decision.REJECTED, "alice", null))
                .thenReturn(aRunWithStatus(runId, RunStatus.FAILED));

        assertThat(postDecision(runId, "{\"decision\":\"rejected\",\"reviewer\":\"alice\"}"))
                .hasStatus(HttpStatus.OK)
                .bodyJson()
                .extractingPath("$.status")
                .isEqualTo("failed");
    }

    @Test
    void missingDecisionReturnsBadRequest() {
        assertInvalidDecisionField("{\"reviewer\":\"alice\"}", "decision");
    }

    @Test
    void missingReviewerReturnsBadRequest() {
        assertInvalidDecisionField("{\"decision\":\"approved\"}", "reviewer");
    }

    @Test
    void reviewerWithASpaceReturnsBadRequest() {
        assertInvalidDecisionField("{\"decision\":\"approved\",\"reviewer\":\"al ice\"}",
                "reviewer");
    }

    @Test
    void reviewerOverSixtyFourCharactersReturnsBadRequest() {
        assertInvalidDecisionField("{\"decision\":\"approved\",\"reviewer\":\"%s\"}"
                .formatted("a".repeat(65)), "reviewer");
    }

    @Test
    void commentOverOneThousandCharactersReturnsBadRequest() {
        assertInvalidDecisionField(
                "{\"decision\":\"approved\",\"reviewer\":\"alice\",\"comment\":\"%s\"}"
                        .formatted("a".repeat(1001)),
                "comment");
    }

    @Test
    void commentWithNulReturnsBadRequest() {
        assertInvalidDecisionField(
                "{\"decision\":\"approved\",\"reviewer\":\"alice\",\"comment\":\"a\\u0000b\"}",
                "comment");
    }

    @Test
    void unknownDecisionReturnsBadRequest() {
        assertUnreadableDecision("{\"decision\":\"approve\",\"reviewer\":\"alice\"}");
    }

    @Test
    void numericDecisionReturnsBadRequest() {
        assertUnreadableDecision("{\"decision\":0,\"reviewer\":\"alice\"}");
    }

    @Test
    void quotedIndexDecisionReturnsBadRequest() {
        assertUnreadableDecision("{\"decision\":\"1\",\"reviewer\":\"alice\"}");
    }

    @Test
    void notAwaitingApprovalReturnsConflictWithItsProblemType() {
        var runId = UUID.randomUUID();
        when(runService.decide(runId, Decision.APPROVED, "alice", null))
                .thenThrow(new RunNotAwaitingApprovalException(runId));

        assertThat(postDecision(runId, "{\"decision\":\"approved\",\"reviewer\":\"alice\"}"))
                .hasStatus(HttpStatus.CONFLICT)
                .bodyJson()
                .extractingPath("$.type")
                .isEqualTo("urn:agent-runner:problem:run-not-awaiting-approval");
    }

    @Test
    void cancelWithMalformedIdReturnsBadRequest() {
        assertThat(mvc.post().uri("/api/v1/runs/not-a-uuid/cancel").exchange())
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .extractingPath("$.type")
                .isEqualTo("urn:agent-runner:problem:validation-failed");
    }

    @Test
    void notCancellableReturnsConflictWithItsProblemType() {
        var runId = UUID.randomUUID();
        when(runService.cancel(eq(runId), any()))
                .thenThrow(new RunNotCancellableException(runId));

        assertThat(mvc.post().uri("/api/v1/runs/{runId}/cancel", runId).exchange())
                .hasStatus(HttpStatus.CONFLICT)
                .bodyJson()
                .extractingPath("$.type")
                .isEqualTo("urn:agent-runner:problem:run-not-cancellable");
    }

    @Test
    void retryWithMalformedIdReturnsBadRequest() {
        assertThat(mvc.post().uri("/api/v1/runs/not-a-uuid/retry").exchange())
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .extractingPath("$.type")
                .isEqualTo("urn:agent-runner:problem:validation-failed");
    }

    @Test
    void retryWithMalformedIdempotencyKeyReturnsBadRequest() {
        var sourceId = UUID.randomUUID();
        when(runService.retry(any(), any())).thenReturn(new RunSubmission(aRun(), true));

        assertThat(mvc.post()
                .uri("/api/v1/runs/{runId}/retry", sourceId)
                .header("Idempotency-Key", "has a space"))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .extractingPath("$.errors[0].field")
                .isEqualTo("Idempotency-Key");
    }

    @Test
    void createdRetryReturnsCreatedWithTheNewRunsLocation() {
        var sourceId = UUID.randomUUID();
        var retried = aRunRetrying(sourceId);
        when(runService.retry(sourceId, null)).thenReturn(new RunSubmission(retried, true));

        assertThat(mvc.post().uri("/api/v1/runs/{runId}/retry", sourceId))
                .hasStatus(HttpStatus.CREATED)
                .hasHeader("Location", "http://localhost/api/v1/runs/" + retried.id())
                .bodyJson()
                .extractingPath("$.retryOf")
                .isEqualTo(sourceId.toString());
    }

    @Test
    void replayedRetryReturnsOk() {
        var sourceId = UUID.randomUUID();
        var retried = aRunRetrying(sourceId);
        when(runService.retry(sourceId, "retry-key-1"))
                .thenReturn(new RunSubmission(retried, false));

        assertThat(mvc.post()
                .uri("/api/v1/runs/{runId}/retry", sourceId)
                .header("Idempotency-Key", "retry-key-1"))
                .hasStatus(HttpStatus.OK)
                .hasHeader("Location", "http://localhost/api/v1/runs/" + retried.id());
    }

    @Test
    void runNotFinishedReturnsConflictWithItsProblemType() {
        var sourceId = UUID.randomUUID();
        when(runService.retry(sourceId, null)).thenThrow(new RunNotFinishedException(sourceId));

        assertThat(mvc.post().uri("/api/v1/runs/{runId}/retry", sourceId))
                .hasStatus(HttpStatus.CONFLICT)
                .bodyJson()
                .extractingPath("$.type")
                .isEqualTo("urn:agent-runner:problem:run-not-finished");
    }

    @ParameterizedTest
    @ValueSource(strings = { "a\\u0000b", "a\\ud800b" })
    void taskPostgresCannotStoreExactlyReturnsBadRequest(final String task) {
        assertThat(mvc.post()
                .uri("/api/v1/runs")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"task\":\"" + task + "\"}"))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .extractingPath("$.errors[0].field")
                .isEqualTo("task");
    }

    @Test
    void unknownRunReturnsNotFound() {
        var runId = UUID.randomUUID();
        when(runService.decide(runId, Decision.APPROVED, "alice", null))
                .thenThrow(new RunNotFoundException(runId));

        assertThat(postDecision(runId, "{\"decision\":\"approved\",\"reviewer\":\"alice\"}"))
                .hasStatus(HttpStatus.NOT_FOUND)
                .bodyJson()
                .extractingPath("$.type")
                .isEqualTo("urn:agent-runner:problem:run-not-found");
    }

    @Test
    void malformedRunIdReturnsBadRequest() {
        assertThat(mvc.post()
                .uri("/api/v1/runs/not-a-uuid/decision")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"approved\",\"reviewer\":\"alice\"}"))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .extractingPath("$.type")
                .isEqualTo("urn:agent-runner:problem:validation-failed");
    }

    private void assertInvalidRunField(final String body, final String field) {
        assertThat(postRun(body))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .extractingPath("$.errors[0].field")
                .isEqualTo(field);
        verify(runService, never()).createRun(any(), any(), any(), any());
    }

    private void assertUnreadableRun(final String body) {
        var result = postRun(body);

        assertThat(result).hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .extractingPath("$.type")
                .isEqualTo("urn:agent-runner:problem:validation-failed");
        assertThat(result).bodyJson().doesNotHavePath("$.errors");
        verify(runService, never()).createRun(any(), any(), any(), any());
    }

    private void assertInvalidListParameter(final String uri, final String field) {
        assertThat(mvc.get().uri(uri))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .extractingPath("$.errors[0].field")
                .isEqualTo(field);
        verify(runService, never()).listRuns(any(), any(), any(), anyInt(), any());
    }

    private MvcTestResult postRun(final String body) {
        return mvc.post()
                .uri("/api/v1/runs")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
                .exchange();
    }

    private void assertInvalidDecisionField(final String body, final String field) {
        assertThat(postDecision(UUID.randomUUID(), body))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .extractingPath("$.errors[0].field")
                .isEqualTo(field);
        verify(runService, never()).decide(any(), any(), any(), any());
    }

    private void assertUnreadableDecision(final String body) {
        var result = postDecision(UUID.randomUUID(), body);

        assertThat(result).hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .extractingPath("$.type")
                .isEqualTo("urn:agent-runner:problem:validation-failed");
        assertThat(result).bodyJson().doesNotHavePath("$.errors");
        verify(runService, never()).decide(any(), any(), any(), any());
    }

    private MvcTestResult postDecision(
            final UUID runId, final String body) {
        return mvc.post()
                .uri("/api/v1/runs/{runId}/decision", runId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
                .exchange();
    }

    private Run aRunWithStatus(final UUID runId, final RunStatus status) {
        var now = Instant.now();

        return new Run(runId, TASK, status, null, 1, "worker-1", now, null, now, now, now,
                RunPriority.NORMAL, List.of(), null);
    }

    private Run aRunRetrying(final UUID sourceId) {
        var now = Instant.now();

        return new Run(UUID.randomUUID(), TASK, RunStatus.QUEUED, null, 0, null, null, null, null,
                now, now, RunPriority.NORMAL, List.of(), sourceId);
    }

    private Run aRun() {
        var now = Instant.now();

        return new Run(UUID.randomUUID(), TASK, RunStatus.QUEUED, null, 0, null, null, null, null,
                now, now, RunPriority.NORMAL, List.of(), null);
    }
}
