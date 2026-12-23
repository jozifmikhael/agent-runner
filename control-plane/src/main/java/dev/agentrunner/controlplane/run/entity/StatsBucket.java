package dev.agentrunner.controlplane.run.entity;

import java.time.Instant;

public record StatsBucket(Instant hourStart, long submitted, long succeeded, long failed,
        long cancelled, long held) {
}
