package dev.agentrunner.controlplane.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HashSet;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import dev.agentrunner.controlplane.support.TestApiKeys;

class ApiKeysTest {

    private static final String CLIENT_KEY_SHA256 =
            "c46a9782ce57837df44ca52e147267f143f3a3f9e256e2ad2039c37b46d6526e";
    private static final String VALID_KEY = "ar_" + "A".repeat(43);
    private static final int GENERATED_KEY_COUNT = 1_000;

    @Test
    void sha256HexMatchesAKnownVector() {
        assertThat(ApiKeys.sha256Hex(TestApiKeys.CLIENT_KEY)).isEqualTo(CLIENT_KEY_SHA256);
    }

    @Test
    void formatAcceptsThePrefixAnd43Base64UrlCharacters() {
        assertThat(ApiKeys.hasValidFormat(VALID_KEY)).isTrue();
        assertThat(ApiKeys.hasValidFormat("ar_" + "-_aZ09".repeat(7) + "A")).isTrue();
    }

    @Test
    void formatRejectsWrongPrefixLengthAndAlphabet() {
        assertThat(ApiKeys.hasValidFormat("xx_" + "A".repeat(43))).isFalse();
        assertThat(ApiKeys.hasValidFormat("AR_" + "A".repeat(43))).isFalse();
        assertThat(ApiKeys.hasValidFormat("ar_" + "A".repeat(42))).isFalse();
        assertThat(ApiKeys.hasValidFormat("ar_" + "A".repeat(44))).isFalse();
        assertThat(ApiKeys.hasValidFormat("ar_" + "A".repeat(42) + "=")).isFalse();
        assertThat(ApiKeys.hasValidFormat("ar_" + "A".repeat(42) + " ")).isFalse();
        assertThat(ApiKeys.hasValidFormat(VALID_KEY + "\n")).isFalse();
        assertThat(ApiKeys.hasValidFormat("")).isFalse();
        assertThat(ApiKeys.hasValidFormat(null)).isFalse();
    }

    @Test
    void generatedKeysHaveTheDocumentedFormatAndAreDistinct() {
        var random = new SecureRandom();

        var keys = IntStream.range(0, GENERATED_KEY_COUNT)
                .mapToObj((i) -> ApiKeys.generate(random))
                .toList();

        assertThat(keys).allMatch(ApiKeys::hasValidFormat);
        assertThat(new HashSet<>(keys)).hasSize(GENERATED_KEY_COUNT);
    }

    @Test
    void generateEncodes32BytesUrlSafeWithoutPadding() {
        var allOnes = new SecureRandom() {
            @Override
            public void nextBytes(final byte[] bytes) {
                Arrays.fill(bytes, (byte) 0xFF);
            }
        };

        assertThat(ApiKeys.generate(allOnes)).isEqualTo("ar_" + "_".repeat(42) + "8");
    }
}
