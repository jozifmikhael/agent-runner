package dev.agentrunner.controlplane.run.entity;

import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

import dev.agentrunner.controlplane.run.exception.InvalidCursorException;

/**
 * Where the previous page ended: the keyset position of its last run. Opaque to clients, who only
 * hand back what {@link #encode()} produced; {@link #decode(String)} rejects anything else.
 */
public record RunCursor(Instant createdAt, UUID id) {

    private static final String SEPARATOR = "|";
    private static final Instant EARLIEST_CREATED_AT = Instant.parse("0001-01-01T00:00:00Z");
    private static final Instant LATEST_CREATED_AT = Instant.parse("9999-12-31T23:59:59.999999Z");
    private static final int NANOS_PER_MICRO = 1000;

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

            var cursor = new RunCursor(Instant.parse(parts[0]), UUID.fromString(parts[1]));
            if (!cursor.isStorable()) {
                throw new InvalidCursorException();
            }

            return cursor;
        } catch (IllegalArgumentException | DateTimeException e) {
            throw new InvalidCursorException();
        }
    }

    // The API accepts years 1 to 9999, which covers every `created_at` this service writes and
    // stays inside `timestamptz`'s range; real cursors also come from a microsecond column.
    private boolean isStorable() {
        return !createdAt.isBefore(EARLIEST_CREATED_AT)
                && !createdAt.isAfter(LATEST_CREATED_AT)
                && createdAt.getNano() % NANOS_PER_MICRO == 0;
    }

    public String encode() {
        var plain = createdAt + SEPARATOR + id;

        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(plain.getBytes(StandardCharsets.UTF_8));
    }
}
