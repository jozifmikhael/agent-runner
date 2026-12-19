package dev.agentrunner.controlplane.run.entity;

import com.fasterxml.jackson.annotation.JsonValue;

public enum RunEventKind {
    STAGE_STARTED("stage_started"), STAGE_COMPLETED("stage_completed"), COMPLETED("completed"),
    LEASE_EXPIRED("lease_expired"), GATE_HELD("gate_held"),
    APPROVED("approved"), REJECTED("rejected"), CANCELLED("cancelled");

    private final String kind;

    RunEventKind(final String kind) {
        this.kind = kind;
    }

    @JsonValue
    public String getKind() {
        return this.kind;
    }
}
