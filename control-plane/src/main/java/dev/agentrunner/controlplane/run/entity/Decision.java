package dev.agentrunner.controlplane.run.entity;

import com.fasterxml.jackson.annotation.JsonValue;

public enum Decision {
    APPROVED("approved", RunStatus.SUCCEEDED), REJECTED("rejected", RunStatus.FAILED);

    private final String decision;
    private final RunStatus resultingStatus;

    Decision(final String decision, final RunStatus resultingStatus) {
        this.decision = decision;
        this.resultingStatus = resultingStatus;
    }

    @JsonValue
    public String getDecision() {
        return this.decision;
    }

    public RunStatus resultingStatus() {
        return this.resultingStatus;
    }
}
