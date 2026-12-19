package dev.agentrunner.controlplane.run.entity;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

public record WorkerList(Instant generatedAt, Duration statsWindow, List<WorkerStatus> workers) {
}
