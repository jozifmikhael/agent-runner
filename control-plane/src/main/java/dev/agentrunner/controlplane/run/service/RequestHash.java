package dev.agentrunner.controlplane.run.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

import dev.agentrunner.controlplane.run.entity.RunPriority;

// Lets an idempotent replay be detected by comparing a fixed-size digest instead of the request
// fields.
final class RequestHash {

    private static final String ALGORITHM = "SHA-256";

    private RequestHash() {
    }

    // A normal, untagged submission hashes the task alone, so keys stored before V15 still replay.
    // The tags are hashed in request order, which is part of the request.
    static String forSubmission(final String task, final RunPriority priority,
            final List<String> tags) {
        if (priority == RunPriority.NORMAL && tags.isEmpty()) {
            return sha256Hex(task);
        }

        return sha256Hex("v2\n" + priority.name() + "\n" + String.join(",", tags) + "\n" + task);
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
