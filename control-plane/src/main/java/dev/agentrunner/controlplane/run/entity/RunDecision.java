package dev.agentrunner.controlplane.run.entity;

import java.time.Instant;

// reviewer is an assertion, not an authenticated identity, until milestone 7; comment may be null.
public record RunDecision(Decision decision, String reviewer, String comment, Instant decidedAt) {
}
