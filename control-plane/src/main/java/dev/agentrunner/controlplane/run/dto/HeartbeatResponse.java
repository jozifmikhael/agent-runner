package dev.agentrunner.controlplane.run.dto;

import java.time.Instant;

import dev.agentrunner.controlplane.run.entity.Run;

public record HeartbeatResponse(Instant leaseExpiresAt) {
    public static HeartbeatResponse from(final Run run) {
        return new HeartbeatResponse(run.leaseExpiresAt());
    }
}
