package dev.agentrunner.controlplane.run.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

// Lets an idempotent replay be detected by comparing a fixed-size digest instead of the task text.
final class RequestHash {

    private static final String ALGORITHM = "SHA-256";

    private RequestHash() {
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
