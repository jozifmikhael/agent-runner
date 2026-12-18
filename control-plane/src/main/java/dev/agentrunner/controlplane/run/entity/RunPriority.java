package dev.agentrunner.controlplane.run.entity;

import com.fasterxml.jackson.annotation.JsonValue;

// Declaration order matches the run_priority Postgres enum, whose order the claim sorts by.
public enum RunPriority {
    LOW("low"), NORMAL("normal"), HIGH("high");

    private final String priority;

    RunPriority(final String priority) {
        this.priority = priority;
    }

    @JsonValue
    public String getPriority() {
        return this.priority;
    }
}
