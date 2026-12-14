package dev.agentrunner.controlplane.support;

import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Shared by every {@code *IT} class and by {@code TestControlplaneApplication} (the
 * {@code bootTestRun} entry point), so there is one throwaway Postgres definition, not two. The
 * container is a static singleton, started once in the static initializer rather than left to
 * Spring: {@code *IT} classes use different {@code @SpringBootTest} configurations (web vs.
 * none), so they do not share one cached Spring context, and a per-context container would start
 * a second Postgres.
 */
@Configuration(proxyBeanMethods = false)
public class PostgresContainerConfig {

    private static final String POSTGRES_IMAGE = "postgres:16";

    // stop() does nothing: Spring stops a container bean when its context closes, and the one
    // shared container must outlive any single context (a test that starts and closes its own
    // application would otherwise take the database from every other class). Ryuk removes it when
    // the JVM exits.
    private static final PostgreSQLContainer POSTGRES_CONTAINER = new PostgreSQLContainer(
            DockerImageName.parse(POSTGRES_IMAGE)) {
        @Override
        public void stop() {
        }
    };

    static {
        POSTGRES_CONTAINER.start();
    }

    @Bean
    @ServiceConnection
    public PostgreSQLContainer postgresContainer() {
        return POSTGRES_CONTAINER;
    }
}
