package dev.agentrunner.controlplane.run.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

public record HeartbeatRequest(@NotNull @Positive Integer attempt) {
}
