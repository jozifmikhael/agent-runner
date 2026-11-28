package dev.agentrunner.controlplane.run.service;

import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import dev.agentrunner.controlplane.run.config.LeaseProperties;
import dev.agentrunner.controlplane.run.entity.CompletionStatus;
import dev.agentrunner.controlplane.run.entity.Run;
import dev.agentrunner.controlplane.run.entity.RunEvent;
import dev.agentrunner.controlplane.run.entity.RunStage;
import dev.agentrunner.controlplane.run.entity.RunWithEvents;
import dev.agentrunner.controlplane.run.exception.IdempotencyKeyConflictException;
import dev.agentrunner.controlplane.run.exception.RunNotFoundException;
import dev.agentrunner.controlplane.run.exception.RunNotHeldException;
import dev.agentrunner.controlplane.run.repository.RunEventRepository;
import dev.agentrunner.controlplane.run.repository.RunRepository;

@Service
public class RunService {

    private final RunRepository runRepository;
    private final RunEventRepository runEventRepository;
    private final LeaseProperties leaseProperties;

    public RunService(final RunRepository runRepository,
            final RunEventRepository runEventRepository, final LeaseProperties leaseProperties) {
        this.runRepository = runRepository;
        this.runEventRepository = runEventRepository;
        this.leaseProperties = leaseProperties;
    }

    public RunSubmission createRun(final String task, final String idempotencyKey) {
        if (idempotencyKey == null) {
            return new RunSubmission(runRepository.createRun(task), true);
        }

        return createIdempotentRun(task, idempotencyKey);
    }

    // No @Transactional: the fallback read on a lost race must run as its own READ COMMITTED
    // statement. A REPEATABLE READ or SERIALIZABLE transaction here would read from a snapshot
    // taken before the winner committed, and could never see its row.
    private RunSubmission createIdempotentRun(final String task, final String idempotencyKey) {
        var requestHash = RequestHash.sha256Hex(task);

        return runRepository.insertIfAbsent(task, idempotencyKey, requestHash)
                .map((run) -> new RunSubmission(run, true))
                .orElseGet(
                        () -> new RunSubmission(replayedRun(idempotencyKey, requestHash), false));
    }

    // The insert lost the race to a row already holding this key; that row, not this request,
    // decides whether the replay is safe or the key was reused for a different task.
    private Run replayedRun(final String idempotencyKey, final String requestHash) {
        var existing = runRepository.findByIdempotencyKey(idempotencyKey)
                .orElseThrow(() -> missingAfterConflict(idempotencyKey));

        if (!existing.requestHash().equals(requestHash)) {
            throw new IdempotencyKeyConflictException();
        }

        return existing.run();
    }

    // Rows are never deleted, so the key found moments ago by insertIfAbsent cannot be gone here.
    private IllegalStateException missingAfterConflict(final String idempotencyKey) {
        return new IllegalStateException(
                "Run with idempotency key %s vanished after a failed insert"
                        .formatted(idempotencyKey));
    }

    public Run findById(final UUID runId) {
        return runRepository.findById(runId).orElseThrow(() -> new RunNotFoundException(runId));
    }

    // Both reads see one snapshot, so a concurrent event cannot land between them.
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RunWithEvents getRunWithEvents(final UUID runId) {
        var run = findById(runId);
        var events = runEventRepository.findByRunId(runId);

        return new RunWithEvents(run, events);
    }

    public Optional<Run> claimNext(final String workerId) {
        return runRepository.claimNext(workerId, leaseProperties.duration().toMillis());
    }

    @Transactional
    public RunEvent recordEvent(final UUID runId, final String workerId, final int attempt,
            final RunStage stage, final String message) {
        var rowsAffected = runRepository.updateStage(runId, workerId, attempt, stage);
        if (rowsAffected == 0) {
            throw notHeldOrNotFound(runId, workerId);
        }

        return runEventRepository.createRunEvent(runId, stage, message);
    }

    // Single statement, so no @Transactional: the ownership check and the write are one UPDATE.
    public Run complete(final UUID runId, final String workerId, final int attempt,
            final CompletionStatus status) {
        return runRepository.complete(runId, workerId, attempt, status)
                .orElseThrow(() -> notHeldOrNotFound(runId, workerId));
    }

    // Single statement, so no @Transactional: the ownership check and the write are one UPDATE.
    public Run heartbeat(final UUID runId, final String workerId, final int attempt) {
        return runRepository
                .heartbeat(runId, workerId, attempt, leaseProperties.duration().toMillis())
                .orElseThrow(() -> notHeldOrNotFound(runId, workerId));
    }

    // Only called after a zero-row update, so this read never decides the write.
    private RuntimeException notHeldOrNotFound(final UUID runId, final String workerId) {
        return runRepository.existsById(runId)
                ? new RunNotHeldException(runId, workerId)
                : new RunNotFoundException(runId);
    }
}
