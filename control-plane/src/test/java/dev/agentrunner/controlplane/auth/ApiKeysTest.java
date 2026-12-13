package dev.agentrunner.controlplane.auth;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import dev.agentrunner.controlplane.support.TestApiKeys;

class ApiKeysTest {

    private static final String CLIENT_KEY_SHA256 =
            "c46a9782ce57837df44ca52e147267f143f3a3f9e256e2ad2039c37b46d6526e";
    private static final String VALID_KEY = "ar_" + "A".repeat(43);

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
}
