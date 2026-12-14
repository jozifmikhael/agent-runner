package dev.agentrunner.controlplane;

import org.springframework.boot.SpringApplication;

import dev.agentrunner.controlplane.support.PostgresContainerConfig;

/**
 * Entry point for {@code bootTestRun}: the control plane on a throwaway Postgres, no {@code .env}
 * or Docker Compose needed. Reuses the same container definition as the integration tests, and
 * the public test API keys ({@code TestApiKeys}) so a worker or client can call it.
 */
public class TestControlplaneApplication {

    public static void main(final String[] args) {
        SpringApplication.from(ControlplaneApplication::main)
                .with(PostgresContainerConfig.class)
                .withAdditionalProfiles("test-keys")
                .run(args);
    }
}
