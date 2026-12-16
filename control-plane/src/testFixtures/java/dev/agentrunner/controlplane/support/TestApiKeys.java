package dev.agentrunner.controlplane.support;

import java.util.Map;

/**
 * Public fixtures, not secrets: the keys whose hashes {@code application-test-keys.yaml}
 * configures for {@code bootTestRun} and the integration tests. Plain strings, so the fixtures
 * need no dependency.
 */
public final class TestApiKeys {

    public static final String CLIENT_KEY = "ar_test-client-key-not-a-secret000000000000000";
    public static final String LIMIT_CLIENT_KEY =
            "ar_test-contract-limit-key-not-a-secret0000000";
    public static final String CONTRACT_WORKER_KEY =
            "ar_test-contract-worker-key-not-a-secret000000";
    public static final String E2E_WORKER_KEY = "ar_test-e2e-worker-key-not-a-secret00000000000";
    public static final String WORKER_1_KEY = "ar_test-worker-1-key-not-a-secret0000000000000";
    public static final String WORKER_2_KEY = "ar_test-worker-2-key-not-a-secret0000000000000";

    private static final String BEARER_PREFIX = "Bearer ";
    private static final Map<String, String> WORKER_KEYS = Map.of(
            "contract-worker", CONTRACT_WORKER_KEY,
            "e2e-worker", E2E_WORKER_KEY,
            "worker-1", WORKER_1_KEY,
            "worker-2", WORKER_2_KEY);

    private TestApiKeys() {
    }

    public static String clientAuthorization() {
        return BEARER_PREFIX + CLIENT_KEY;
    }

    public static String workerAuthorization(final String workerId) {
        var key = WORKER_KEYS.get(workerId);
        if (key == null) {
            throw new IllegalArgumentException("No test key for worker " + workerId);
        }

        return BEARER_PREFIX + key;
    }
}
