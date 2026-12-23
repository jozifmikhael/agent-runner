package dev.agentrunner.controlplane.run.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import dev.agentrunner.controlplane.run.entity.RunPriority;

// Lets an idempotent replay be detected by comparing a fixed-size digest instead of the request
// fields.
final class RequestHash {

    private static final String ALGORITHM = "SHA-256";
    // The NUL cannot appear in a submitted task (RunRequest.task is @PostgresText), so a task
    // hashed alone never equals a prefixed preimage, and the prefixes tell those two apart.
    private static final String SUBMISSION_PREFIX = "v2\u0000";
    private static final String RETRY_PREFIX = "retry\u0000";

    private RequestHash() {
    }

    // A normal, untagged submission hashes the task alone, so keys stored before V15 still replay.
    // The tags are hashed in request order, which is part of the request.
    static String forSubmission(final String task, final RunPriority priority,
            final List<String> tags) {
        if (priority == RunPriority.NORMAL && tags.isEmpty()) {
            return sha256Hex(task);
        }

        return sha256Hex(SUBMISSION_PREFIX + priority.name() + "\n" + String.join(",", tags) + "\n"
                + task);
    }

    static String forRetry(final UUID sourceRunId) {
        return sha256Hex(RETRY_PREFIX + sourceRunId);
    }

    static String sha256Hex(final String value) {
        try {
            var bytes = value.getBytes(StandardCharsets.UTF_8);
            var digest = MessageDigest.getInstance(ALGORITHM).digest(bytes);

            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(ALGORITHM + " is not available", e);
        }
    }
}
