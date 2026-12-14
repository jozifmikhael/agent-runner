package dev.agentrunner.controlplane.auth;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class ApiKeyGeneratorTest {

    private static final String KEY_LINE_PREFIX = "key: ";
    private static final String HASH_LINE_PREFIX = "sha256: ";

    @Test
    void printsKeyAndMatchingHash(final CapturedOutput output) {
        ApiKeyGenerator.main(new String[0]);

        var lines = output.getOut().lines().toList();
        assertThat(lines).hasSize(2);
        assertThat(lines.get(0)).startsWith(KEY_LINE_PREFIX);
        var key = lines.get(0).substring(KEY_LINE_PREFIX.length());
        assertThat(ApiKeys.hasValidFormat(key)).isTrue();
        assertThat(lines.get(1)).isEqualTo(HASH_LINE_PREFIX + ApiKeys.sha256Hex(key));
        assertThat(output.getErr()).isEmpty();
    }
}
