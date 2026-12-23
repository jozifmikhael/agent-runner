package dev.agentrunner.controlplane.run.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import dev.agentrunner.controlplane.run.entity.RunPriority;

class RequestHashTest {

    @Test
    void retryHashDiffersFromTheSubmissionOfItsNewlinePreimage() {
        var sourceRunId = UUID.randomUUID();

        assertThat(RequestHash.forRetry(sourceRunId)).isNotEqualTo(
                RequestHash.forSubmission("retry\n" + sourceRunId, RunPriority.NORMAL,
                        List.of()));
    }

    @Test
    void plainTaskDiffersFromTheSubmissionItSpellsOut() {
        assertThat(RequestHash.forSubmission("v2\nHIGH\n\nx", RunPriority.NORMAL, List.of()))
                .isNotEqualTo(RequestHash.forSubmission("x", RunPriority.HIGH, List.of()));
    }
}
