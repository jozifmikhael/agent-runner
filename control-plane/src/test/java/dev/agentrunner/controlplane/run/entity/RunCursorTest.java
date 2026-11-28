package dev.agentrunner.controlplane.run.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.agentrunner.controlplane.run.exception.InvalidCursorException;

class RunCursorTest {

    private static final Instant CREATED_AT = Instant.parse("2026-01-02T03:04:05.123456Z");
    private static final UUID ID = UUID.fromString("5f0c1d52-8a0e-4c5b-9a34-0c1f1f6d2f10");

    @Test
    void aDecodedCursorEqualsTheEncodedOne() {
        var cursor = new RunCursor(CREATED_AT, ID);

        assertThat(RunCursor.decode(cursor.encode())).isEqualTo(cursor);
    }

    @Test
    void anEncodedCursorUsesOnlyUrlSafeCharactersWithoutPadding() {
        var encoded = new RunCursor(CREATED_AT, ID).encode();

        assertThat(encoded).matches("[A-Za-z0-9_-]+");
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "not a cursor!", "bm90LWEtY3Vyc29y" })
    void garbageIsRejected(final String garbage) {
        assertThatThrownBy(() -> RunCursor.decode(garbage))
                .isInstanceOf(InvalidCursorException.class);
    }

    @Test
    void aCursorWithAnUnparseableTimestampIsRejected() {
        var encoded = encodeRaw("yesterday|" + ID);

        assertThatThrownBy(() -> RunCursor.decode(encoded))
                .isInstanceOf(InvalidCursorException.class);
    }

    @Test
    void aCursorWithAnUnparseableIdIsRejected() {
        var encoded = encodeRaw(CREATED_AT + "|not-a-uuid");

        assertThatThrownBy(() -> RunCursor.decode(encoded))
                .isInstanceOf(InvalidCursorException.class);
    }

    @Test
    void aCursorWithAnExtraPartIsRejected() {
        var encoded = encodeRaw(CREATED_AT + "|" + ID + "|extra");

        assertThatThrownBy(() -> RunCursor.decode(encoded))
                .isInstanceOf(InvalidCursorException.class);
    }

    private static String encodeRaw(final String plain) {
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(plain.getBytes(StandardCharsets.UTF_8));
    }
}
