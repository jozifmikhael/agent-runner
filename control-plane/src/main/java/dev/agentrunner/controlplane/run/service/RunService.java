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

    public Run createRun(final String task) {
        return runRepository.createRun(task);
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
