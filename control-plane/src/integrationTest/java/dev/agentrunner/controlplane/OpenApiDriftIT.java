package dev.agentrunner.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.client.RestTestClient;

import dev.agentrunner.controlplane.support.PostgresContainerConfig;
import tools.jackson.core.util.DefaultIndenter;
import tools.jackson.core.util.DefaultPrettyPrinter;
import tools.jackson.core.util.Separators;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The dashboard generates its types from {@code control-plane/openapi.json}, so the API's
 * description must never change without that file changing in the same PR.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@Import(PostgresContainerConfig.class)
class OpenApiDriftIT {

    private static final String UPDATE_FLAG = "updateOpenApi";
    private static final String FILE_PROPERTY = "openApiFile";
    private static final String DEFAULT_FILE = "openapi.json";

    // Sorted keys and fixed indentation, so the committed file diffs readably and the same API
    // always renders to the same text.
    private static final JsonMapper CANONICAL_JSON = JsonMapper.builder()
            .defaultPrettyPrinter(new DefaultPrettyPrinter(Separators.createDefaultInstance()
                    .withObjectNameValueSpacing(Separators.Spacing.AFTER))
                    .withArrayIndenter(DefaultIndenter.SYSTEM_LINEFEED_INSTANCE))
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .enable(SerializationFeature.INDENT_OUTPUT)
            .build();

    @Autowired
    private RestTestClient restTestClient;

    @Test
    void theCommittedOpenApiDocumentMatchesWhatTheApplicationServes() throws IOException {
        var generated = canonical(fetchApiDocs());
        var file = Path.of(System.getProperty(FILE_PROPERTY, DEFAULT_FILE));

        if (Boolean.getBoolean(UPDATE_FLAG)) {
            Files.writeString(file, generated, StandardCharsets.UTF_8);
            return;
        }

        assertThat(normalizeLineEndings(Files.readString(file, StandardCharsets.UTF_8)))
                .as("control-plane/openapi.json is out of date with the API. Regenerate it with "
                        + "`./gradlew integrationTest -PupdateOpenApi` and commit the diff.")
                .isEqualTo(generated);
    }

    @Test
    void theDocumentIsOpenApi31WithClientAndWorkerTags() {
        restTestClient.get()
                .uri("/v3/api-docs")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.openapi").value((version) -> assertThat(version.toString())
                        .startsWith("3.1"))
                .jsonPath("$.paths['/api/v1/runs'].get.tags[0]").isEqualTo("client")
                .jsonPath("$.paths['/api/v1/runs/stream'].get.tags[0]").isEqualTo("client")
                .jsonPath("$.paths['/api/v1/workers/{workerId}/claims'].post.tags[0]")
                .isEqualTo("worker");
    }

    @Test
    void swaggerUiIsNotServedByDefault() {
        restTestClient.get()
                .uri("/swagger-ui/index.html")
                .exchange()
                .expectStatus().isNotFound();
    }

    private String fetchApiDocs() {
        return restTestClient.get()
                .uri("/v3/api-docs")
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();
    }

    private static String canonical(final String json) {
        var tree = CANONICAL_JSON.readValue(json, Object.class);

        return normalizeLineEndings(CANONICAL_JSON.writeValueAsString(tree)) + "\n";
    }

    private static String normalizeLineEndings(final String text) {
        return text.replace("\r\n", "\n");
    }
}
