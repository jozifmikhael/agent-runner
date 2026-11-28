package dev.agentrunner.controlplane;

import org.springframework.boot.SpringApplication;

import dev.agentrunner.controlplane.support.PostgresContainerConfig;

/**
 * Entry point for {@code bootTestRun}: the control plane on a throwaway Postgres, no {@code .env}
 * or Docker Compose needed. Reuses the same container definition as the integration tests.
 */
public class TestControlplaneApplication {

    public static void main(final String[] args) {
        SpringApplication.from(ControlplaneApplication::main)
                .with(PostgresContainerConfig.class)
                .run(args);
    }
}
