package dev.agentrunner.controlplane.run.entity;

import com.fasterxml.jackson.annotation.JsonValue;

public enum WorkerState {
    BUSY("busy"), IDLE("idle"), OFFLINE("offline");

    private final String state;

    WorkerState(final String state) {
        this.state = state;
    }

    @JsonValue
    public String getState() {
        return this.state;
    }
}
