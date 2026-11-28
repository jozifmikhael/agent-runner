package dev.agentrunner.controlplane.run.entity;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.UUID;

import dev.agentrunner.controlplane.run.exception.InvalidCursorException;

/**
 * Where the previous page ended: the keyset position of its last run. Opaque to clients, who only
 * hand back what {@link #encode()} produced; {@link #decode(String)} rejects anything else.
 */
public record RunCursor(Instant createdAt, UUID id) {

    private static final String SEPARATOR = "|";

    public static RunCursor of(final Run run) {
        return new RunCursor(run.createdAt(), run.id());
    }

    public static RunCursor decode(final String encoded) {
        try {
            var decoded = new String(Base64.getUrlDecoder().decode(encoded),
                    StandardCharsets.UTF_8);
            var parts = decoded.split("\\" + SEPARATOR, -1);
            if (parts.length != 2) {
                throw new InvalidCursorException();
            }

            return new RunCursor(Instant.parse(parts[0]), UUID.fromString(parts[1]));
        } catch (IllegalArgumentException | DateTimeParseException e) {
            throw new InvalidCursorException();
        }
    }

    public String encode() {
        var plain = createdAt + SEPARATOR + id;

        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(plain.getBytes(StandardCharsets.UTF_8));
    }
}
