package dev.agentrunner.controlplane.run.entity;

import java.time.Instant;

// reviewer is a label the authenticated client supplies; the API key identifies the client, not the person. comment may be null.
public record RunDecision(Decision decision, String reviewer, String comment, Instant decidedAt) {
}
