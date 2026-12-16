package dev.agentrunner.controlplane.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;

import dev.agentrunner.controlplane.auth.ApiKeys;

class TestApiKeysTest {

    @Test
    void everyTestKeyHashesToItsConfiguredValue() throws IOException {
        var configured = configuredHashes();
        var keys = Map.of(
                "test-client", TestApiKeys.CLIENT_KEY,
                "contract-limit-client", TestApiKeys.LIMIT_CLIENT_KEY,
                "contract-worker", TestApiKeys.CONTRACT_WORKER_KEY,
                "e2e-worker", TestApiKeys.E2E_WORKER_KEY,
                "worker-1", TestApiKeys.WORKER_1_KEY,
                "worker-2", TestApiKeys.WORKER_2_KEY);

        assertThat(configured.keySet()).containsExactlyInAnyOrderElementsOf(keys.keySet());
        keys.forEach((holder, key) -> {
            assertThat(ApiKeys.hasValidFormat(key)).as("format of %s", holder).isTrue();
            assertThat(ApiKeys.sha256Hex(key)).as("hash of %s", holder)
                    .isEqualTo(configured.get(holder));
        });
    }

    @Test
    void aWorkerWithNoTestKeyIsRejected() {
        assertThatThrownBy(() -> TestApiKeys.workerAuthorization("worker-3"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("No test key for worker worker-3");
    }

    // Holder name (client name or worker id) to the configured hash.
    private static Map<String, String> configuredHashes() throws IOException {
        var source = new YamlPropertySourceLoader()
                .load("test-keys", new ClassPathResource("application-test-keys.yaml"))
                .getFirst();
        var hashes = new LinkedHashMap<String, String>();
        for (var list : List.of("clients", "workers")) {
            var holderProperty = list.equals("clients") ? "name" : "worker-id";
            for (var i = 0; source.containsProperty(prefix(list, i) + ".sha256"); i++) {
                var holder = source.getProperty(prefix(list, i) + "." + holderProperty);
                hashes.put(String.valueOf(holder),
                        String.valueOf(source.getProperty(prefix(list, i) + ".sha256")));
            }
        }

        return hashes;
    }

    private static String prefix(final String list, final int index) {
        return "agent-runner.auth." + list + "[" + index + "]";
    }
}
