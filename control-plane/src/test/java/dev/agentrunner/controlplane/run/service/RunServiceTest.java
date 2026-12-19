package dev.agentrunner.controlplane.run.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;

import dev.agentrunner.controlplane.run.config.GateProperties;
import dev.agentrunner.controlplane.run.config.LeaseProperties;
import dev.agentrunner.controlplane.run.config.QueueProperties;
import dev.agentrunner.controlplane.run.entity.Completion;
import dev.agentrunner.controlplane.run.entity.CompletionStatus;
import dev.agentrunner.controlplane.run.entity.Decision;
import dev.agentrunner.controlplane.run.entity.Evaluation;
import dev.agentrunner.controlplane.run.entity.NewStageEvent;
import dev.agentrunner.controlplane.run.entity.Run;
import dev.agentrunner.controlplane.run.entity.RunPriority;
import dev.agentrunner.controlplane.run.entity.RunCursor;
import dev.agentrunner.controlplane.run.entity.RunStage;
import dev.agentrunner.controlplane.run.entity.WorkerEventKind;
import dev.agentrunner.controlplane.run.entity.RunStatus;
import dev.agentrunner.controlplane.run.entity.StageUsage;
import dev.agentrunner.controlplane.run.exception.IdempotencyKeyConflictException;
import dev.agentrunner.controlplane.run.exception.QueueFullException;
import dev.agentrunner.controlplane.run.exception.RunNotAwaitingApprovalException;
import dev.agentrunner.controlplane.run.exception.RunNotCancellableException;
import dev.agentrunner.controlplane.run.exception.RunNotFoundException;
import dev.agentrunner.controlplane.run.exception.RunNotFinishedException;
import dev.agentrunner.controlplane.run.exception.RunNotHeldException;
import dev.agentrunner.controlplane.run.metrics.RunMetrics;
import dev.agentrunner.controlplane.run.repository.ExistingRun;
import dev.agentrunner.controlplane.run.repository.RunEventRepository;
import dev.agentrunner.controlplane.run.repository.RunRepository;

@ExtendWith(MockitoExtension.class)
class RunServiceTest {

    private static final UUID RUN_ID = UUID.randomUUID();
    private static final String WORKER_ID = "worker-1";
    private static final int ATTEMPT = 1;
    private static final Duration LEASE_DURATION = Duration.ofSeconds(30);
    private static final String IDEMPOTENCY_KEY = "retry-key-1";
    private static final String TASK = "do the thing";
    private static final Evaluation PASSING = new Evaluation(true, new BigDecimal("1.000"),
            List.of());
    private static final int MAX_QUEUE_DEPTH = 5;
    private static final Duration QUEUE_RETRY_AFTER = Duration.ofSeconds(7);
    private static final Duration SHORT_WAIT = Duration.ofMillis(100);
    private static final Duration LONG_WAIT = Duration.ofSeconds(30);

    @Mock
    private RunRepository runRepository;

    @Mock
    private RunEventRepository runEventRepository;

    @Mock
    private LeaseProperties leaseProperties;

    @Spy
    private QueueProperties queueProperties = new QueueProperties(MAX_QUEUE_DEPTH,
            QUEUE_RETRY_AFTER);

    @Spy
    private EvaluationGate gate = new EvaluationGate(
            new GateProperties(new BigDecimal("0.800")));

    @Spy
    private ClaimSignal claimSignal = new ClaimSignal();

    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

    @Spy
    private RunMetrics metrics = new RunMetrics(meterRegistry);

    @InjectMocks
    private RunService runService;

    private final NewStageEvent event = new NewStageEvent(WorkerEventKind.STAGE_STARTED,
            RunStage.PLAN, "msg", null, null);

    @Test
    void recordEventOnMissingRunThrowsRunNotFoundException() {
        when(runRepository.updateStage(RUN_ID, WORKER_ID, ATTEMPT, RunStage.PLAN)).thenReturn(0);
        when(runRepository.existsById(RUN_ID)).thenReturn(false);

        assertThatThrownBy(
                () -> runService.recordEvent(RUN_ID, WORKER_ID, ATTEMPT, event))
                .isInstanceOf(RunNotFoundException.class);
    }

    @Test
    void recordEventOnRunHeldBySomeoneElseThrowsRunNotHeldException() {
        when(runRepository.updateStage(RUN_ID, WORKER_ID, ATTEMPT, RunStage.PLAN)).thenReturn(0);
        when(runRepository.existsById(RUN_ID)).thenReturn(true);

        assertThatThrownBy(
                () -> runService.recordEvent(RUN_ID, WORKER_ID, ATTEMPT, event))
                .isInstanceOf(RunNotHeldException.class);
    }

    @Test
    void completeOnMissingRunThrowsRunNotFoundException() {
        when(runRepository.complete(eq(RUN_ID), eq(WORKER_ID), eq(ATTEMPT), any()))
                .thenReturn(Optional.empty());
        when(runRepository.existsById(RUN_ID)).thenReturn(false);

        assertThatThrownBy(
                () -> runService.complete(RUN_ID, WORKER_ID, ATTEMPT,
                        CompletionStatus.SUCCEEDED, null, null, PASSING))
                .isInstanceOf(RunNotFoundException.class);
    }

    @Test
    void completeOnRunHeldBySomeoneElseThrowsRunNotHeldException() {
        when(runRepository.complete(eq(RUN_ID), eq(WORKER_ID), eq(ATTEMPT), any()))
                .thenReturn(Optional.empty());
        when(runRepository.existsById(RUN_ID)).thenReturn(true);

        assertThatThrownBy(
                () -> runService.complete(RUN_ID, WORKER_ID, ATTEMPT,
                        CompletionStatus.SUCCEEDED, null, null, PASSING))
                .isInstanceOf(RunNotHeldException.class);
    }

    @Test
    void completeSucceededAtTheThresholdStoresSucceeded() {
        var evaluation = new Evaluation(true, new BigDecimal("0.800"), List.of());
        whenCompleteSucceeds();

        runService.complete(RUN_ID, WORKER_ID, ATTEMPT, CompletionStatus.SUCCEEDED, "done",
                "answer", evaluation);

        assertThat(storedCompletion()).isEqualTo(
                new Completion(RunStatus.SUCCEEDED, "done", "answer", evaluation, null));
    }

    @Test
    void completeSucceededBelowTheThresholdStoresAwaitingApprovalWithTheHeldMessage() {
        var evaluation = new Evaluation(true, new BigDecimal("0.799"), List.of("weak"));
        whenCompleteSucceeds();

        runService.complete(RUN_ID, WORKER_ID, ATTEMPT, CompletionStatus.SUCCEEDED, "done",
                "answer", evaluation);

        assertThat(storedCompletion()).isEqualTo(new Completion(RunStatus.AWAITING_APPROVAL,
                "done", "answer", evaluation,
                "passed=true score=0.799 min-score=0.800"));
    }

    @Test
    void completeFailedStoresFailedWithoutAGateMessage() {
        whenCompleteSucceeds();

        runService.complete(RUN_ID, WORKER_ID, ATTEMPT, CompletionStatus.FAILED, "boom", null,
                null);

        assertThat(storedCompletion())
                .isEqualTo(new Completion(RunStatus.FAILED, "boom", null, null, null));
    }

    @Test
    void decideOnMissingRunThrowsRunNotFoundException() {
        when(runRepository.decide(eq(RUN_ID), any(), any(), any(), any()))
                .thenReturn(Optional.empty());
        when(runRepository.existsById(RUN_ID)).thenReturn(false);

        assertThatThrownBy(
                () -> runService.decide(RUN_ID, Decision.APPROVED, "alice", null))
                .isInstanceOf(RunNotFoundException.class);
    }

    @Test
    void decideOnRunNotAwaitingApprovalThrowsRunNotAwaitingApprovalException() {
        when(runRepository.decide(eq(RUN_ID), any(), any(), any(), any()))
                .thenReturn(Optional.empty());
        when(runRepository.existsById(RUN_ID)).thenReturn(true);

        assertThatThrownBy(
                () -> runService.decide(RUN_ID, Decision.APPROVED, "alice", "looks fine"))
                .isInstanceOf(RunNotAwaitingApprovalException.class)
                .hasMessage("Run %s is not awaiting approval".formatted(RUN_ID));
    }

    @Test
    void decidePassesTheResultingStatusToTheRepository() {
        when(runRepository.decide(eq(RUN_ID), eq(RunStatus.FAILED), eq(Decision.REJECTED),
                eq("alice"), eq("too risky"))).thenReturn(Optional.of(aRun()));

        runService.decide(RUN_ID, Decision.REJECTED, "alice", "too risky");

        verify(runRepository).decide(RUN_ID, RunStatus.FAILED, Decision.REJECTED, "alice",
                "too risky");
    }

    private void whenCompleteSucceeds() {
        when(runRepository.complete(eq(RUN_ID), eq(WORKER_ID), eq(ATTEMPT), any()))
                .thenReturn(Optional.of(aRun()));
    }

    private Completion storedCompletion() {
        var captor = ArgumentCaptor.forClass(Completion.class);
        verify(runRepository).complete(eq(RUN_ID), eq(WORKER_ID), eq(ATTEMPT), captor.capture());

        return captor.getValue();
    }

    @Test
    void claimNextWithNoWaitReturnsEmptyAfterOneAttemptWhenNothingIsQueued() {
        when(leaseProperties.duration()).thenReturn(LEASE_DURATION);
        when(runRepository.claimNext(WORKER_ID, LEASE_DURATION.toMillis()))
                .thenReturn(Optional.empty());

        assertThat(runService.claimNext(WORKER_ID, Duration.ZERO)).isEmpty();
        verify(runRepository, times(1)).claimNext(WORKER_ID, LEASE_DURATION.toMillis());
    }

    @Test
    void claimNextReturnsEmptyOnceTheWaitElapsesWithNoSignal() {
        when(leaseProperties.duration()).thenReturn(LEASE_DURATION);
        when(runRepository.claimNext(WORKER_ID, LEASE_DURATION.toMillis()))
                .thenReturn(Optional.empty());

        var startedAt = System.nanoTime();
        var claimed = runService.claimNext(WORKER_ID, SHORT_WAIT);

        assertThat(claimed).isEmpty();
        assertThat(Duration.ofNanos(System.nanoTime() - startedAt))
                .isGreaterThanOrEqualTo(SHORT_WAIT);
    }

    @Test
    void claimNextTriesAgainWhenSignalledAndReturnsTheRunWithoutWaitingOutTheDeadline() {
        var run = aRun();
        when(leaseProperties.duration()).thenReturn(LEASE_DURATION);
        when(runRepository.claimNext(WORKER_ID, LEASE_DURATION.toMillis()))
                .thenAnswer((invocation) -> {
                    claimSignal.signal();
                    return Optional.empty();
                })
                .thenReturn(Optional.of(run));

        var startedAt = System.nanoTime();
        var claimed = runService.claimNext(WORKER_ID, LONG_WAIT);

        assertThat(claimed).contains(run);
        assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isLessThan(LONG_WAIT);
    }

    @Test
    void claimNextStopsWaitingWhenInterrupted() {
        when(leaseProperties.duration()).thenReturn(LEASE_DURATION);
        when(runRepository.claimNext(WORKER_ID, LEASE_DURATION.toMillis()))
                .thenReturn(Optional.empty());
        Thread.currentThread().interrupt();

        try {
            assertThat(runService.claimNext(WORKER_ID, LONG_WAIT)).isEmpty();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void heartbeatOnMissingRunThrowsRunNotFoundException() {
        when(leaseProperties.duration()).thenReturn(LEASE_DURATION);
        when(runRepository.heartbeat(RUN_ID, WORKER_ID, ATTEMPT, LEASE_DURATION.toMillis()))
                .thenReturn(Optional.empty());
        when(runRepository.existsById(RUN_ID)).thenReturn(false);

        assertThatThrownBy(() -> runService.heartbeat(RUN_ID, WORKER_ID, ATTEMPT))
                .isInstanceOf(RunNotFoundException.class);
    }

    @Test
    void heartbeatOnRunHeldBySomeoneElseThrowsRunNotHeldException() {
        when(leaseProperties.duration()).thenReturn(LEASE_DURATION);
        when(runRepository.heartbeat(RUN_ID, WORKER_ID, ATTEMPT, LEASE_DURATION.toMillis()))
                .thenReturn(Optional.empty());
        when(runRepository.existsById(RUN_ID)).thenReturn(true);

        assertThatThrownBy(() -> runService.heartbeat(RUN_ID, WORKER_ID, ATTEMPT))
                .isInstanceOf(RunNotHeldException.class);
    }

    @Test
    void createRunAtMaxQueueDepthThrowsQueueFullExceptionAndInsertsNothing() {
        when(runRepository.countQueued()).thenReturn((long) MAX_QUEUE_DEPTH);

        assertThatThrownBy(() -> runService.createRun(TASK, RunPriority.NORMAL, List.of(), null))
                .isInstanceOfSatisfying(QueueFullException.class,
                        (exception) -> assertThat(exception.retryAfter())
                                .isEqualTo(QUEUE_RETRY_AFTER));
        verify(runRepository, never()).createRun(anyString(), any(), any());
        verify(runRepository, never()).insertIfAbsent(anyString(), any(), any(), anyString(),
                anyString());
    }

    @Test
    void createRunJustBelowMaxQueueDepthInsertsTheRun() {
        var run = aRun();
        when(runRepository.countQueued()).thenReturn((long) MAX_QUEUE_DEPTH - 1);
        when(runRepository.createRun(TASK, RunPriority.NORMAL, List.of())).thenReturn(run);

        assertThat(runService.createRun(TASK, RunPriority.NORMAL, List.of(), null).run())
                .isEqualTo(run);
    }

    @Test
    void createRunWithoutAnIdempotencyKeyAlwaysInsertsANewRun() {
        var run = aRun();
        when(runRepository.createRun(TASK, RunPriority.NORMAL, List.of())).thenReturn(run);

        var submission = runService.createRun(TASK, RunPriority.NORMAL, List.of(), null);

        assertThat(submission.created()).isTrue();
        assertThat(submission.run()).isEqualTo(run);
    }

    @Test
    void createRunWithAFirstUseOfAnIdempotencyKeyInsertsANewRun() {
        var run = aRun();
        var requestHash = RequestHash.sha256Hex(TASK);
        when(runRepository.insertIfAbsent(TASK, RunPriority.NORMAL, List.of(), IDEMPOTENCY_KEY,
                requestHash))
                .thenReturn(Optional.of(run));

        var submission = runService.createRun(TASK, RunPriority.NORMAL, List.of(), IDEMPOTENCY_KEY);

        assertThat(submission.created()).isTrue();
        assertThat(submission.run()).isEqualTo(run);
    }

    @Test
    void createRunReplayedWithTheSameKeyAndTaskReturnsTheExistingRunUncreated() {
        var existingRun = aRun();
        var requestHash = RequestHash.sha256Hex(TASK);
        when(runRepository.findByIdempotencyKey(IDEMPOTENCY_KEY))
                .thenReturn(Optional.of(new ExistingRun(existingRun, requestHash)));

        var submission = runService.createRun(TASK, RunPriority.NORMAL, List.of(), IDEMPOTENCY_KEY);

        assertThat(submission.created()).isFalse();
        assertThat(submission.run()).isEqualTo(existingRun);
        verify(runRepository, never()).insertIfAbsent(anyString(), any(), any(), anyString(),
                anyString());
    }

    @Test
    void createRunReplaysAnExistingKeyEvenWhenTheQueueIsFull() {
        var existingRun = aRun();
        var requestHash = RequestHash.sha256Hex(TASK);
        when(runRepository.findByIdempotencyKey(IDEMPOTENCY_KEY))
                .thenReturn(Optional.of(new ExistingRun(existingRun, requestHash)));

        var submission = runService.createRun(TASK, RunPriority.NORMAL, List.of(), IDEMPOTENCY_KEY);

        assertThat(submission.run()).isEqualTo(existingRun);
        verify(runRepository, never()).countQueued();
    }

    @Test
    void createRunWithAnExistingKeyAndADifferentTaskConflictsEvenWhenTheQueueIsFull() {
        var differentHash = RequestHash.sha256Hex("a different task");
        when(runRepository.findByIdempotencyKey(IDEMPOTENCY_KEY))
                .thenReturn(Optional.of(new ExistingRun(aRun(), differentHash)));

        assertThatThrownBy(
                () -> runService.createRun(TASK, RunPriority.NORMAL, List.of(), IDEMPOTENCY_KEY))
                .isInstanceOf(IdempotencyKeyConflictException.class);
        verify(runRepository, never()).countQueued();
    }

    @Test
    void createRunWithANewKeyIsRefusedWhenTheQueueIsFull() {
        when(runRepository.findByIdempotencyKey(IDEMPOTENCY_KEY)).thenReturn(Optional.empty());
        when(runRepository.countQueued()).thenReturn((long) MAX_QUEUE_DEPTH);

        assertThatThrownBy(
                () -> runService.createRun(TASK, RunPriority.NORMAL, List.of(), IDEMPOTENCY_KEY))
                .isInstanceOf(QueueFullException.class);
        verify(runRepository, never()).insertIfAbsent(anyString(), any(), any(), anyString(),
                anyString());
    }

    @Test
    void createRunThatLosesTheInsertRaceReplaysTheWinner() {
        var winner = aRun();
        var requestHash = RequestHash.sha256Hex(TASK);
        when(runRepository.findByIdempotencyKey(IDEMPOTENCY_KEY))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(new ExistingRun(winner, requestHash)));
        when(runRepository.insertIfAbsent(TASK, RunPriority.NORMAL, List.of(), IDEMPOTENCY_KEY,
                requestHash))
                .thenReturn(Optional.empty());

        var submission = runService.createRun(TASK, RunPriority.NORMAL, List.of(), IDEMPOTENCY_KEY);

        assertThat(submission.created()).isFalse();
        assertThat(submission.run()).isEqualTo(winner);
    }

    @Test
    void createRunThatLosesTheInsertRaceToADifferentTaskConflicts() {
        var requestHash = RequestHash.sha256Hex(TASK);
        var differentHash = RequestHash.sha256Hex("a different task");
        when(runRepository.findByIdempotencyKey(IDEMPOTENCY_KEY))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(new ExistingRun(aRun(), differentHash)));
        when(runRepository.insertIfAbsent(TASK, RunPriority.NORMAL, List.of(), IDEMPOTENCY_KEY,
                requestHash))
                .thenReturn(Optional.empty());

        assertThatThrownBy(
                () -> runService.createRun(TASK, RunPriority.NORMAL, List.of(), IDEMPOTENCY_KEY))
                .isInstanceOf(IdempotencyKeyConflictException.class);
    }

    @Test
    void listRunsWithAnExtraRowReturnsTheFirstLimitRowsAndACursorAtTheLastOfThem() {
        var rows = List.of(aRunWithId(), aRunWithId(), aRunWithId());
        when(runRepository.findPage(null, null, null, null, 3)).thenReturn(rows);

        var page = runService.listRuns(null, null, null, 2, null);

        assertThat(page.items()).containsExactly(rows.get(0), rows.get(1));
        assertThat(page.next()).isEqualTo(RunCursor.of(rows.get(1)));
    }

    @Test
    void listRunsWithNoExtraRowReturnsEveryRowAndNoCursor() {
        var rows = List.of(aRunWithId(), aRunWithId());
        when(runRepository.findPage(RunStatus.QUEUED, null, null, null, 3)).thenReturn(rows);

        var page = runService.listRuns(RunStatus.QUEUED, null, null, 2, null);

        assertThat(page.items()).isEqualTo(rows);
        assertThat(page.next()).isNull();
    }

    @Test
    void createdSubmissionCountsOnce() {
        when(runRepository.createRun(TASK, RunPriority.NORMAL, List.of())).thenReturn(aRun());

        runService.createRun(TASK, RunPriority.NORMAL, List.of(), null);

        assertThat(count("agent_runner.runs.submitted")).isEqualTo(1.0);
    }

    @Test
    void replayIsNotCounted() {
        when(runRepository.findByIdempotencyKey(IDEMPOTENCY_KEY)).thenReturn(Optional
                .of(new ExistingRun(aRun(), RequestHash.sha256Hex(TASK))));

        runService.createRun(TASK, RunPriority.NORMAL, List.of(), IDEMPOTENCY_KEY);

        assertThat(count("agent_runner.runs.submitted")).isZero();
    }

    @Test
    void heldCompletionIsNotFinished() {
        var evaluation = new Evaluation(true, new BigDecimal("0.799"), List.of());
        whenCompleteSucceeds();

        runService.complete(RUN_ID, WORKER_ID, ATTEMPT, CompletionStatus.SUCCEEDED, "done",
                "answer", evaluation);

        assertThat(count("agent_runner.runs.finished", "status", "succeeded")).isZero();
        assertThat(count("agent_runner.runs.finished", "status", "failed")).isZero();
    }

    @Test
    void refusedCancelIsNotCounted() {
        when(runRepository.cancel(RUN_ID, "test-client")).thenReturn(Optional.empty());
        when(runRepository.existsById(RUN_ID)).thenReturn(true);

        assertThatThrownBy(() -> runService.cancel(RUN_ID, "test-client"))
                .isInstanceOf(RunNotCancellableException.class);

        assertThat(count("agent_runner.runs.finished", "status", "cancelled")).isZero();
    }

    @Test
    void succeededCompletionCountsAsSucceeded() {
        whenCompleteSucceeds();

        runService.complete(RUN_ID, WORKER_ID, ATTEMPT, CompletionStatus.SUCCEEDED, "done",
                "answer", PASSING);

        assertThat(count("agent_runner.runs.finished", "status", "succeeded")).isEqualTo(1.0);
        assertThat(count("agent_runner.runs.finished", "status", "failed")).isZero();
    }

    @Test
    void failedCompletionCountsAsFailed() {
        whenCompleteSucceeds();

        runService.complete(RUN_ID, WORKER_ID, ATTEMPT, CompletionStatus.FAILED, "boom", null,
                null);

        assertThat(count("agent_runner.runs.finished", "status", "failed")).isEqualTo(1.0);
        assertThat(count("agent_runner.runs.finished", "status", "succeeded")).isZero();
    }

    @Test
    void decisionCountsByResultingStatus() {
        when(runRepository.decide(eq(RUN_ID), any(), any(), any(), any()))
                .thenReturn(Optional.of(aRun()));

        runService.decide(RUN_ID, Decision.APPROVED, "alice", null);
        runService.decide(RUN_ID, Decision.REJECTED, "alice", null);
        runService.decide(RUN_ID, Decision.REJECTED, "alice", null);

        assertThat(count("agent_runner.runs.finished", "status", "succeeded")).isEqualTo(1.0);
        assertThat(count("agent_runner.runs.finished", "status", "failed")).isEqualTo(2.0);
    }

    @Test
    void emptyClaimRecordsEmpty() {
        when(leaseProperties.duration()).thenReturn(LEASE_DURATION);
        when(runRepository.claimNext(WORKER_ID, LEASE_DURATION.toMillis()))
                .thenReturn(Optional.empty());

        runService.claimNext(WORKER_ID, Duration.ZERO);

        assertThat(claimWaits("empty")).isEqualTo(1);
        assertThat(claimWaits("claimed")).isZero();
    }

    @Test
    void successfulClaimRecordsClaimed() {
        when(leaseProperties.duration()).thenReturn(LEASE_DURATION);
        when(runRepository.claimNext(WORKER_ID, LEASE_DURATION.toMillis()))
                .thenReturn(Optional.of(aRun()));

        runService.claimNext(WORKER_ID, Duration.ZERO);

        assertThat(claimWaits("claimed")).isEqualTo(1);
        assertThat(claimWaits("empty")).isZero();
    }

    @Test
    void eventWithUsageIncrementsEachKind() {
        when(runRepository.updateStage(RUN_ID, WORKER_ID, ATTEMPT, RunStage.PLAN)).thenReturn(1);
        var usage = new StageUsage("model-a", 11, 7, 5, 0);
        var withUsage = new NewStageEvent(WorkerEventKind.STAGE_COMPLETED, RunStage.PLAN, "msg",
                null, usage);

        runService.recordEvent(RUN_ID, WORKER_ID, ATTEMPT, withUsage);

        assertThat(tokens("model-a", "input")).isEqualTo(11.0);
        assertThat(tokens("model-a", "output")).isEqualTo(7.0);
        assertThat(tokens("model-a", "cache_read")).isEqualTo(5.0);
        assertThat(meterRegistry.find("agent_runner.llm.tokens").tag("kind", "cache_creation")
                .counter()).isNull();
    }

    @Test
    void eventWithoutUsageRecordsNoTokens() {
        when(runRepository.updateStage(RUN_ID, WORKER_ID, ATTEMPT, RunStage.PLAN)).thenReturn(1);

        runService.recordEvent(RUN_ID, WORKER_ID, ATTEMPT, event);

        assertThat(meterRegistry.find("agent_runner.llm.tokens").counters()).isEmpty();
    }

    @Test
    void retryWithAKeyThatInsertsNothingForAnUnfinishedSourceIsConflict() {
        when(runRepository.findByIdempotencyKey(IDEMPOTENCY_KEY)).thenReturn(Optional.empty());
        when(runRepository.insertRetry(eq(RUN_ID), eq(IDEMPOTENCY_KEY), anyString()))
                .thenReturn(Optional.empty());
        when(runRepository.existsById(RUN_ID)).thenReturn(true);

        assertThatThrownBy(() -> runService.retry(RUN_ID, IDEMPOTENCY_KEY))
                .isInstanceOf(RunNotFinishedException.class);
    }

    @Test
    void retryWithAKeyThatInsertsNothingForAnUnknownSourceIsNotFound() {
        when(runRepository.findByIdempotencyKey(IDEMPOTENCY_KEY)).thenReturn(Optional.empty());
        when(runRepository.insertRetry(eq(RUN_ID), eq(IDEMPOTENCY_KEY), anyString()))
                .thenReturn(Optional.empty());
        when(runRepository.existsById(RUN_ID)).thenReturn(false);

        assertThatThrownBy(() -> runService.retry(RUN_ID, IDEMPOTENCY_KEY))
                .isInstanceOf(RunNotFoundException.class);
    }

    @Test
    void createdRetryCountsOnce() {
        when(runRepository.insertRetry(RUN_ID, null, null)).thenReturn(Optional.of(aRun()));

        runService.retry(RUN_ID, null);

        assertThat(count("agent_runner.runs.submitted")).isEqualTo(1.0);
    }

    @Test
    void replayedRetryIsNotCounted() {
        when(runRepository.findByIdempotencyKey(IDEMPOTENCY_KEY)).thenReturn(Optional.of(
                new ExistingRun(aRun(), RequestHash.forRetry(RUN_ID))));

        var submission = runService.retry(RUN_ID, IDEMPOTENCY_KEY);

        assertThat(submission.created()).isFalse();
        assertThat(count("agent_runner.runs.submitted")).isZero();
    }

    private double count(final String name, final String... tags) {
        var counter = meterRegistry.find(name).tags(tags).counter();

        return counter == null ? 0.0 : counter.count();
    }

    private long claimWaits(final String result) {
        var timer = meterRegistry.find("agent_runner.claim.wait").tag("result", result).timer();

        return timer == null ? 0 : timer.count();
    }

    private double tokens(final String model, final String kind) {
        return count("agent_runner.llm.tokens", "model", model, "kind", kind);
    }

    private Run aRun() {
        var now = Instant.now();

        return new Run(RUN_ID, TASK, RunStatus.QUEUED, null, 0, null, null, null, null, now, now,
                RunPriority.NORMAL, List.of(), null);
    }

    private Run aRunWithId() {
        var now = Instant.now();

        return new Run(UUID.randomUUID(), TASK, RunStatus.QUEUED, null, 0, null, null, null, null,
                now, now, RunPriority.NORMAL, List.of(), null);
    }
}
