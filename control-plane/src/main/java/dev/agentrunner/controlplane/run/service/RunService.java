package dev.agentrunner.controlplane.run.service;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import dev.agentrunner.controlplane.run.config.LeaseProperties;
import dev.agentrunner.controlplane.run.config.QueueProperties;
import dev.agentrunner.controlplane.run.entity.Completion;
import dev.agentrunner.controlplane.run.entity.CompletionStatus;
import dev.agentrunner.controlplane.run.entity.Decision;
import dev.agentrunner.controlplane.run.entity.Evaluation;
import dev.agentrunner.controlplane.run.entity.NewStageEvent;
import dev.agentrunner.controlplane.run.entity.Run;
import dev.agentrunner.controlplane.run.entity.RunEvent;
import dev.agentrunner.controlplane.run.entity.RunCursor;
import dev.agentrunner.controlplane.run.entity.RunPage;
import dev.agentrunner.controlplane.run.entity.RunPriority;
import dev.agentrunner.controlplane.run.entity.RunStage;
import dev.agentrunner.controlplane.run.entity.RunStatus;
import dev.agentrunner.controlplane.run.entity.RunWithEvents;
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

@Service
public class RunService {

    private final RunRepository runRepository;
    private final RunEventRepository runEventRepository;
    private final LeaseProperties leaseProperties;
    private final QueueProperties queueProperties;
    private final ClaimSignal claimSignal;
    private final EvaluationGate gate;
    private final RunMetrics metrics;

    public RunService(final RunRepository runRepository,
            final RunEventRepository runEventRepository, final LeaseProperties leaseProperties,
            final QueueProperties queueProperties, final ClaimSignal claimSignal,
            final EvaluationGate gate, final RunMetrics metrics) {
        this.runRepository = runRepository;
        this.runEventRepository = runEventRepository;
        this.leaseProperties = leaseProperties;
        this.queueProperties = queueProperties;
        this.claimSignal = claimSignal;
        this.gate = gate;
        this.metrics = metrics;
    }

    public RunSubmission createRun(final String task, final RunPriority priority,
            final List<String> tags, final String idempotencyKey) {
        var submission = submit(task, priority, List.copyOf(tags), idempotencyKey);
        if (submission.created()) {
            metrics.runSubmitted();
        }

        return submission;
    }

    private RunSubmission submit(final String task, final RunPriority priority,
            final List<String> tags, final String idempotencyKey) {
        if (idempotencyKey == null) {
            admitOrReject();

            return new RunSubmission(runRepository.createRun(task, priority, tags), true);
        }

        return createIdempotentRun(task, priority, tags, idempotencyKey);
    }

    // The key is looked up before admission, so a retry of a run that already exists gets its
    // stored result (or 422) whatever the queue depth is: refusing it would make the client
    // believe a run that will execute was never created.
    //
    // No @Transactional: the fallback read on a lost race must run as its own READ COMMITTED
    // statement. A REPEATABLE READ or SERIALIZABLE transaction here would read from a snapshot
    // taken before the winner committed, and could never see its row.
    private RunSubmission createIdempotentRun(final String task, final RunPriority priority,
            final List<String> tags, final String idempotencyKey) {
        var requestHash = RequestHash.forSubmission(task, priority, tags);

        return runRepository.findByIdempotencyKey(idempotencyKey)
                .map((existing) -> replay(existing, requestHash))
                .orElseGet(() -> insertOrReplay(task, priority, tags, idempotencyKey,
                        requestHash));
    }

    private RunSubmission insertOrReplay(final String task, final RunPriority priority,
            final List<String> tags, final String idempotencyKey, final String requestHash) {
        admitOrReject();

        return runRepository.insertIfAbsent(task, priority, tags, idempotencyKey, requestHash)
                .map((run) -> new RunSubmission(run, true))
                .orElseGet(() -> replay(findAfterLostRace(idempotencyKey), requestHash));
    }

    public RunSubmission retry(final UUID sourceRunId, final String idempotencyKey) {
        var submission = idempotencyKey == null ? insertRetry(sourceRunId, null, null)
                : retryIdempotently(sourceRunId, idempotencyKey);
        if (submission.created()) {
            metrics.runSubmitted();
        }

        return submission;
    }

    // Same order and the same no-@Transactional reasoning as createIdempotentRun.
    private RunSubmission retryIdempotently(final UUID sourceRunId, final String idempotencyKey) {
        var requestHash = RequestHash.forRetry(sourceRunId);

        return runRepository.findByIdempotencyKey(idempotencyKey)
                .map((existing) -> replay(existing, requestHash))
                .orElseGet(() -> insertRetry(sourceRunId, idempotencyKey, requestHash));
    }

    private RunSubmission insertRetry(final UUID sourceRunId, final String idempotencyKey,
            final String requestHash) {
        admitOrReject();

        return runRepository.insertRetry(sourceRunId, idempotencyKey, requestHash)
                .map((run) -> new RunSubmission(run, true))
                .orElseGet(() -> replayOrExplainNoInsert(sourceRunId, idempotencyKey,
                        requestHash));
    }

    // Zero rows with a key can mean a lost race, where the winner's row holds the key, or no
    // finished source, where no row does; a re-read tells them apart. Unlike findAfterLostRace, a
    // missing row is expected.
    private RunSubmission replayOrExplainNoInsert(final UUID sourceRunId,
            final String idempotencyKey, final String requestHash) {
        if (idempotencyKey != null) {
            var existing = runRepository.findByIdempotencyKey(idempotencyKey);
            if (existing.isPresent()) {
                return replay(existing.get(), requestHash);
            }
        }

        throw notFinishedOrNotFound(sourceRunId);
    }

    // Only called after a zero-row insert, so this read never decides the write.
    private RuntimeException notFinishedOrNotFound(final UUID runId) {
        return runRepository.existsById(runId)
                ? new RunNotFinishedException(runId)
                : new RunNotFoundException(runId);
    }

    // The count and the insert are separate statements, so concurrent submits can overshoot the
    // limit by the number of requests in flight; backpressure only needs it to be roughly right.
    private void admitOrReject() {
        if (runRepository.countQueued() >= queueProperties.maxDepth()) {
            throw new QueueFullException(queueProperties.maxDepth(),
                    queueProperties.retryAfter());
        }
    }

    // The stored row, not this request, decides whether the replay is safe or the key was reused
    // for a different request.
    private RunSubmission replay(final ExistingRun existing, final String requestHash) {
        if (!existing.requestHash().equals(requestHash)) {
            throw new IdempotencyKeyConflictException();
        }

        return new RunSubmission(existing.run(), false);
    }

    private ExistingRun findAfterLostRace(final String idempotencyKey) {
        return runRepository.findByIdempotencyKey(idempotencyKey)
                .orElseThrow(() -> missingAfterConflict(idempotencyKey));
    }

    // Rows are never deleted, so the key found moments ago by insertIfAbsent cannot be gone here.
    private IllegalStateException missingAfterConflict(final String idempotencyKey) {
        return new IllegalStateException(
                "Run with idempotency key %s vanished after a failed insert"
                        .formatted(idempotencyKey));
    }

    // One row beyond the limit tells whether another page exists without a second count query.
    public RunPage listRuns(final RunStatus status, final String tag, final String search,
            final int limit, final RunCursor cursor) {
        var rows = runRepository.findPage(status, tag, search, cursor, limit + 1);
        if (rows.size() <= limit) {
            return new RunPage(rows, null);
        }

        var items = rows.subList(0, limit);

        return new RunPage(items, RunCursor.of(items.getLast()));
    }

    public Run findById(final UUID runId) {
        return runRepository.findById(runId).orElseThrow(() -> new RunNotFoundException(runId));
    }

    // Both reads see one snapshot, so a concurrent event cannot land between them.
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RunWithEvents getRunWithEvents(final UUID runId) {
        var run = findById(runId);
        var result = runRepository.findResultById(runId).orElse(null);
        var evaluation = runRepository.findEvaluationById(runId).orElse(null);
        var decision = runRepository.findDecisionById(runId).orElse(null);
        var usage = runEventRepository.sumUsageByRunId(runId).orElse(null);
        var events = runEventRepository.findByRunId(runId);

        return new RunWithEvents(run, result, evaluation, decision, usage, events);
    }

    // Each attempt is its own statement and no database connection is held while waiting. The
    // generation is read before the attempt, so a run queued right after an empty attempt wakes
    // the wait instead of being slept through.
    public Optional<Run> claimNext(final String workerId, final Duration wait) {
        var startedAt = System.nanoTime();
        var claimed = claimOrWait(workerId, wait);
        metrics.claimWaited(claimed.isPresent(), Duration.ofNanos(System.nanoTime() - startedAt));

        return claimed;
    }

    private Optional<Run> claimOrWait(final String workerId, final Duration wait) {
        var deadline = System.nanoTime() + wait.toNanos();

        while (true) {
            var seenGeneration = claimSignal.currentGeneration();
            var claimed = runRepository.claimNext(workerId, leaseProperties.duration().toMillis());
            var remainingNanos = deadline - System.nanoTime();
            if (claimed.isPresent() || remainingNanos <= 0) {
                return claimed;
            }

            try {
                claimSignal.awaitSignalAfter(seenGeneration, Duration.ofNanos(remainingNanos));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
        }
    }

    @Transactional
    public RunEvent recordEvent(final UUID runId, final String workerId, final int attempt,
            final NewStageEvent event) {
        var rowsAffected = runRepository.updateStage(runId, workerId, attempt, event.stage());
        if (rowsAffected == 0) {
            throw notHeldOrNotFound(runId, workerId);
        }

        var stored = runEventRepository.createRunEvent(runId, workerId, attempt, event);
        // Counted before the commit: a commit failure over-counts, which a rare retry accepts.
        if (event.usage() != null) {
            metrics.tokensUsed(event.usage());
        }

        return stored;
    }

    // Single statement, so no @Transactional: the ownership check and the write are one UPDATE.
    public Run complete(final UUID runId, final String workerId, final int attempt,
            final CompletionStatus status, final String message, final String result,
            final Evaluation evaluation) {
        var gated = gate.statusFor(status, evaluation);
        var heldMessage = gated == RunStatus.AWAITING_APPROVAL ? gate.heldMessage(evaluation)
                : null;
        var completion = new Completion(gated, message, result, evaluation, heldMessage);

        var completed = runRepository.complete(runId, workerId, attempt, completion)
                .orElseThrow(() -> notHeldOrNotFound(runId, workerId));
        if (gated != RunStatus.AWAITING_APPROVAL) {
            metrics.runFinished(gated);
        }

        return completed;
    }

    // Single statement, so no @Transactional: the ownership check and the write are one UPDATE.
    public Run heartbeat(final UUID runId, final String workerId, final int attempt) {
        return runRepository
                .heartbeat(runId, workerId, attempt, leaseProperties.duration().toMillis())
                .orElseThrow(() -> notHeldOrNotFound(runId, workerId));
    }

    // Single statement, so no @Transactional: the status check and the write are one UPDATE, and
    // under READ COMMITTED a second reviewer waits for the row lock, re-checks and matches nothing.
    public Run decide(final UUID runId, final Decision decision, final String reviewer,
            final String comment) {
        var decided = runRepository
                .decide(runId, decision.resultingStatus(), decision, reviewer, comment)
                .orElseThrow(() -> notAwaitingApprovalOrNotFound(runId));
        metrics.runFinished(decision.resultingStatus());

        return decided;
    }

    // Single statement, so no @Transactional: the status check, the write and the event are one
    // statement, and under READ COMMITTED a racing claim or second cancel re-checks the row.
    public Run cancel(final UUID runId, final String clientName) {
        var cancelled = runRepository.cancel(runId, clientName)
                .orElseThrow(() -> notCancellableOrNotFound(runId));
        metrics.runFinished(RunStatus.CANCELLED);

        return cancelled;
    }

    // Only called after a zero-row update, so this read never decides the write.
    private RuntimeException notCancellableOrNotFound(final UUID runId) {
        return runRepository.existsById(runId)
                ? new RunNotCancellableException(runId)
                : new RunNotFoundException(runId);
    }

    // Only called after a zero-row update, so this read never decides the write.
    private RuntimeException notAwaitingApprovalOrNotFound(final UUID runId) {
        return runRepository.existsById(runId)
                ? new RunNotAwaitingApprovalException(runId)
                : new RunNotFoundException(runId);
    }

    // Only called after a zero-row update, so this read never decides the write.
    private RuntimeException notHeldOrNotFound(final UUID runId, final String workerId) {
        return runRepository.existsById(runId)
                ? new RunNotHeldException(runId, workerId)
                : new RunNotFoundException(runId);
    }
}
