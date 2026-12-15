package dev.agentrunner.controlplane.run.metrics;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import dev.agentrunner.controlplane.run.entity.RunStatus;
import dev.agentrunner.controlplane.run.entity.StageUsage;

// The only place these meters are declared. No tag carries a run id, worker id, client, task or
// key: every value is from a fixed set, except the model, which ModelTag bounds.
@Component
public class RunMetrics {

    static final String RUNS_SUBMITTED = "agent_runner.runs.submitted";
    static final String RUNS_FINISHED = "agent_runner.runs.finished";
    static final String CLAIM_WAIT = "agent_runner.claim.wait";
    static final String LEASE_EXPIRATIONS = "agent_runner.lease.expirations";
    static final String QUEUE_DEPTH = "agent_runner.queue.depth";
    static final String RUNS_AWAITING_APPROVAL = "agent_runner.runs.awaiting_approval";
    static final String LLM_TOKENS = "agent_runner.llm.tokens";

    static final String TAG_STATUS = "status";
    static final String TAG_RESULT = "result";
    static final String TAG_OUTCOME = "outcome";
    static final String TAG_MODEL = "model";
    static final String TAG_KIND = "kind";

    private static final String RESULT_CLAIMED = "claimed";
    private static final String RESULT_EMPTY = "empty";
    private static final String OUTCOME_REQUEUED = "requeued";
    private static final String OUTCOME_FAILED = "failed";
    private static final String KIND_INPUT = "input";
    private static final String KIND_OUTPUT = "output";
    private static final String KIND_CACHE_READ = "cache_read";
    private static final String KIND_CACHE_CREATION = "cache_creation";

    private final MeterRegistry registry;
    private final ModelTag modelTag = new ModelTag();
    // NaN, not 0, until the first refresh: "not measured yet" must not read as an empty queue.
    private final AtomicReference<Double> queueDepth = new AtomicReference<>(Double.NaN);
    private final AtomicReference<Double> awaitingApproval = new AtomicReference<>(Double.NaN);

    public RunMetrics(final MeterRegistry registry) {
        this.registry = registry;
        Gauge.builder(QUEUE_DEPTH, queueDepth, AtomicReference::get).register(registry);
        Gauge.builder(RUNS_AWAITING_APPROVAL, awaitingApproval, AtomicReference::get)
                .register(registry);
    }

    public void runSubmitted() {
        registry.counter(RUNS_SUBMITTED).increment();
    }

    // Only a terminal status counts; the caller never passes a held or queued one.
    public void runFinished(final RunStatus status) {
        registry.counter(RUNS_FINISHED, TAG_STATUS, status.getStatus()).increment();
    }

    public void claimWaited(final boolean claimed, final Duration waited, final String workerId) {
        Timer.builder(CLAIM_WAIT)
                .tag(TAG_RESULT, claimed ? RESULT_CLAIMED : RESULT_EMPTY).tag("worker", workerId)
                .register(registry)
                .record(waited);
    }

    public void leaseExpired(final RunStatus resultingStatus) {
        var outcome = resultingStatus == RunStatus.QUEUED ? OUTCOME_REQUEUED : OUTCOME_FAILED;
        registry.counter(LEASE_EXPIRATIONS, TAG_OUTCOME, outcome).increment();
    }

    public void tokensUsed(final StageUsage usage) {
        var model = modelTag.valueFor(usage.model());
        addTokens(model, KIND_INPUT, usage.inputTokens());
        addTokens(model, KIND_OUTPUT, usage.outputTokens());
        addTokens(model, KIND_CACHE_READ, usage.cacheReadInputTokens());
        addTokens(model, KIND_CACHE_CREATION, usage.cacheCreationInputTokens());
    }

    public void queueCountsRefreshed(final long queued, final long held) {
        queueDepth.set((double) queued);
        awaitingApproval.set((double) held);
    }

    private void addTokens(final String model, final String kind, final int count) {
        if (count > 0) {
            registry.counter(LLM_TOKENS, TAG_MODEL, model, TAG_KIND, kind).increment(count);
        }
    }
}
