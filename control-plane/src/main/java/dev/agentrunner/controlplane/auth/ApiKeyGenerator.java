package dev.agentrunner.controlplane.auth;

import java.security.SecureRandom;

// Run with plain `java`, never through a Gradle task: Gradle copies task output into its daemon
// log, which would write the key to disk. Stdout only, so nothing else carries the key.
public final class ApiKeyGenerator {

    private ApiKeyGenerator() {
    }

    public static void main(final String[] args) {
        var key = ApiKeys.generate(new SecureRandom());

        System.out.println("key: " + key);
        System.out.println("sha256: " + ApiKeys.sha256Hex(key));
    }
}
