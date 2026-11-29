package dev.agentrunner.controlplane.run.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import dev.agentrunner.controlplane.run.entity.CompletionStatus;
import dev.agentrunner.controlplane.run.entity.Run;
import dev.agentrunner.controlplane.run.entity.RunStatus;
import dev.agentrunner.controlplane.run.exception.RunNotFoundException;
import dev.agentrunner.controlplane.run.exception.RunNotHeldException;
import dev.agentrunner.controlplane.run.service.RunService;

@WebMvcTest(WorkerController.class)
class WorkerControllerTest {

    private static final String WORKER_ID = "worker-1";
    private static final UUID RUN_ID = UUID.randomUUID();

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
                now, now);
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
        when(runService.complete(RUN_ID, WORKER_ID, 1, CompletionStatus.SUCCEEDED))
                .thenThrow(new RunNotHeldException(RUN_ID, WORKER_ID));

        assertThat(mvc.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/completion", WORKER_ID, RUN_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"attempt\":1,\"status\":\"succeeded\"}"))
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
        when(runService.complete(RUN_ID, WORKER_ID, 1, CompletionStatus.SUCCEEDED))
                .thenThrow(new RunNotHeldException(RUN_ID, WORKER_ID));

        assertThat(mvc.post()
                .uri("/api/v1/workers/{workerId}/runs/{runId}/completion", WORKER_ID, RUN_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"attempt\":1,\"status\":\"succeeded\"}"))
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
}
