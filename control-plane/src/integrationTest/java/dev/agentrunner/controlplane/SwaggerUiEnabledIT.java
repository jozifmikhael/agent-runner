package dev.agentrunner.controlplane;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.client.RestTestClient;

import dev.agentrunner.controlplane.support.PostgresContainerConfig;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "agent-runner.api-docs.ui-enabled=true")
@AutoConfigureRestTestClient
@Import(PostgresContainerConfig.class)
class SwaggerUiEnabledIT {

    @Autowired
    private RestTestClient restTestClient;

    @Test
    void swaggerUiIsServedWhenTheFlagIsOn() {
        restTestClient.get()
                .uri("/swagger-ui/index.html")
                .exchange()
                .expectStatus().isOk();
    }
}
