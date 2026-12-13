package dev.agentrunner.controlplane.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.regex.Pattern;

// The one place that says what an API key looks like and how it is stored. Keys are 256 bits of
// randomness, so a fast hash is enough: there is nothing to brute-force, and a KDF would only
// slow down every request.
public final class ApiKeys {

    private static final String ALGORITHM = "SHA-256";
    private static final Pattern KEY_FORMAT = Pattern.compile("ar_[A-Za-z0-9_-]{43}");

    private ApiKeys() {
    }

    // matches(), never find() with an end anchor: Java's $ also accepts a trailing line break.
    public static boolean hasValidFormat(final String key) {
        return key != null && KEY_FORMAT.matcher(key).matches();
    }

    public static String sha256Hex(final String key) {
        try {
            var bytes = key.getBytes(StandardCharsets.UTF_8);
            var digest = MessageDigest.getInstance(ALGORITHM).digest(bytes);

            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(ALGORITHM + " is not available", e);
        }
    }
}
