package dev.agentrunner.controlplane.auth;

import java.security.SecureRandom;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.RestTestClient;

import dev.agentrunner.controlplane.support.PostgresContainerConfig;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@Import(PostgresContainerConfig.class)
class ApiKeyGeneratorIT {

    private static final String RUNS_PATH = "/api/v1/runs";
    // Exists only in this JVM and opens only this test's throwaway control plane.
    private static final String GENERATED_KEY = ApiKeys.generate(new SecureRandom());

    @Autowired
    private RestTestClient restTestClient;

    // Boot takes a list whole from one property source, so this replaces the test-keys clients.
    @DynamicPropertySource
    static void generatedClient(final DynamicPropertyRegistry registry) {
        registry.add("agent-runner.auth.clients[0].name", () -> "generated-client");
        registry.add("agent-runner.auth.clients[0].sha256",
                () -> ApiKeys.sha256Hex(GENERATED_KEY));
    }

    @Test
    void generatedKeyAuthenticatesAgainstTheRunningApi() {
        restTestClient.get()
                .uri(RUNS_PATH)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + GENERATED_KEY)
                .exchange()
                .expectStatus().isOk();
    }
}
