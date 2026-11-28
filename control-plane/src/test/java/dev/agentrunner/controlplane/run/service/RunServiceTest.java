package dev.agentrunner.controlplane.run.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import dev.agentrunner.controlplane.run.config.LeaseProperties;
import dev.agentrunner.controlplane.run.entity.CompletionStatus;
import dev.agentrunner.controlplane.run.entity.Run;
import dev.agentrunner.controlplane.run.entity.RunStage;
import dev.agentrunner.controlplane.run.entity.RunStatus;
import dev.agentrunner.controlplane.run.exception.IdempotencyKeyConflictException;
import dev.agentrunner.controlplane.run.exception.RunNotFoundException;
import dev.agentrunner.controlplane.run.exception.RunNotHeldException;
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

    @Mock
    private RunRepository runRepository;

    @Mock
    private RunEventRepository runEventRepository;

    @Mock
    private LeaseProperties leaseProperties;

    @InjectMocks
    private RunService runService;

    @Test
    void recordEventOnMissingRunThrowsRunNotFoundException() {
        when(runRepository.updateStage(RUN_ID, WORKER_ID, ATTEMPT, RunStage.PLAN)).thenReturn(0);
        when(runRepository.existsById(RUN_ID)).thenReturn(false);

        assertThatThrownBy(
                () -> runService.recordEvent(RUN_ID, WORKER_ID, ATTEMPT, RunStage.PLAN, "msg"))
                .isInstanceOf(RunNotFoundException.class);
    }

    @Test
    void recordEventOnRunHeldBySomeoneElseThrowsRunNotHeldException() {
        when(runRepository.updateStage(RUN_ID, WORKER_ID, ATTEMPT, RunStage.PLAN)).thenReturn(0);
        when(runRepository.existsById(RUN_ID)).thenReturn(true);

        assertThatThrownBy(
                () -> runService.recordEvent(RUN_ID, WORKER_ID, ATTEMPT, RunStage.PLAN, "msg"))
                .isInstanceOf(RunNotHeldException.class);
    }

    @Test
    void completeOnMissingRunThrowsRunNotFoundException() {
        when(runRepository.complete(RUN_ID, WORKER_ID, ATTEMPT, CompletionStatus.SUCCEEDED))
                .thenReturn(Optional.empty());
        when(runRepository.existsById(RUN_ID)).thenReturn(false);

        assertThatThrownBy(
                () -> runService.complete(RUN_ID, WORKER_ID, ATTEMPT, CompletionStatus.SUCCEEDED))
                .isInstanceOf(RunNotFoundException.class);
    }

    @Test
    void completeOnRunHeldBySomeoneElseThrowsRunNotHeldException() {
        when(runRepository.complete(RUN_ID, WORKER_ID, ATTEMPT, CompletionStatus.SUCCEEDED))
                .thenReturn(Optional.empty());
        when(runRepository.existsById(RUN_ID)).thenReturn(true);

        assertThatThrownBy(
                () -> runService.complete(RUN_ID, WORKER_ID, ATTEMPT, CompletionStatus.SUCCEEDED))
                .isInstanceOf(RunNotHeldException.class);
    }

    @Test
    void claimNextPassesThroughAnEmptyResultWhenNothingIsQueued() {
        when(leaseProperties.duration()).thenReturn(LEASE_DURATION);
        when(runRepository.claimNext(WORKER_ID, LEASE_DURATION.toMillis()))
                .thenReturn(Optional.empty());

        assertThat(runService.claimNext(WORKER_ID)).isEmpty();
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
    void createRunWithoutAnIdempotencyKeyAlwaysInsertsANewRun() {
        var run = aRun();
        when(runRepository.createRun(TASK)).thenReturn(run);

        var submission = runService.createRun(TASK, null);

        assertThat(submission.created()).isTrue();
        assertThat(submission.run()).isEqualTo(run);
    }

    @Test
    void createRunWithAFirstUseOfAnIdempotencyKeyInsertsANewRun() {
        var run = aRun();
        var requestHash = RequestHash.sha256Hex(TASK);
        when(runRepository.insertIfAbsent(TASK, IDEMPOTENCY_KEY, requestHash))
                .thenReturn(Optional.of(run));

        var submission = runService.createRun(TASK, IDEMPOTENCY_KEY);

        assertThat(submission.created()).isTrue();
        assertThat(submission.run()).isEqualTo(run);
    }

    @Test
    void createRunReplayedWithTheSameKeyAndTaskReturnsTheExistingRunUncreated() {
        var existingRun = aRun();
        var requestHash = RequestHash.sha256Hex(TASK);
        when(runRepository.insertIfAbsent(TASK, IDEMPOTENCY_KEY, requestHash))
                .thenReturn(Optional.empty());
        when(runRepository.findByIdempotencyKey(IDEMPOTENCY_KEY))
                .thenReturn(Optional.of(new ExistingRun(existingRun, requestHash)));

        var submission = runService.createRun(TASK, IDEMPOTENCY_KEY);

        assertThat(submission.created()).isFalse();
        assertThat(submission.run()).isEqualTo(existingRun);
    }

    @Test
    void createRunWithTheSameKeyButADifferentTaskThrowsIdempotencyKeyConflictException() {
        var requestHash = RequestHash.sha256Hex(TASK);
        var differentHash = RequestHash.sha256Hex("a different task");
        when(runRepository.insertIfAbsent(TASK, IDEMPOTENCY_KEY, requestHash))
                .thenReturn(Optional.empty());
        when(runRepository.findByIdempotencyKey(IDEMPOTENCY_KEY))
                .thenReturn(Optional.of(new ExistingRun(aRun(), differentHash)));

        assertThatThrownBy(() -> runService.createRun(TASK, IDEMPOTENCY_KEY))
                .isInstanceOf(IdempotencyKeyConflictException.class);
    }

    private Run aRun() {
        var now = Instant.now();

        return new Run(RUN_ID, TASK, RunStatus.QUEUED, null, 0, null, null, null, null, now, now);
    }
}
