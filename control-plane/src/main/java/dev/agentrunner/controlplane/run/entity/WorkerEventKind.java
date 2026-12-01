package dev.agentrunner.controlplane.run.entity;

import com.fasterxml.jackson.annotation.JsonValue;

// The kinds a worker may report; every other RunEventKind is written by the control plane.
public enum WorkerEventKind {
    STAGE_STARTED("stage_started", RunEventKind.STAGE_STARTED),
    STAGE_COMPLETED("stage_completed", RunEventKind.STAGE_COMPLETED);

    private final String kind;
    private final RunEventKind eventKind;

    WorkerEventKind(final String kind, final RunEventKind eventKind) {
        this.kind = kind;
        this.eventKind = eventKind;
    }

    @JsonValue
    public String getKind() {
        return this.kind;
    }

    public RunEventKind eventKind() {
        return this.eventKind;
    }
}
