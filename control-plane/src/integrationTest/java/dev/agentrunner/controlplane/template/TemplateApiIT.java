package dev.agentrunner.controlplane.template;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient;

import dev.agentrunner.controlplane.run.entity.RunPriority;
import dev.agentrunner.controlplane.support.PostgresContainerConfig;
import dev.agentrunner.controlplane.support.TestApiKeys;
import dev.agentrunner.controlplane.template.dto.TemplateListResponse;
import dev.agentrunner.controlplane.template.dto.TemplateRequest;
import dev.agentrunner.controlplane.template.dto.TemplateResponse;
import dev.agentrunner.controlplane.template.exception.TemplateNameTakenException;
import dev.agentrunner.controlplane.template.service.TemplateService;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@Import(PostgresContainerConfig.class)
class TemplateApiIT {

    private static final String TEMPLATES = "/api/v1/runs/templates";
    private static final String OTHER_ORIGIN = "http://evil.example";
    private static final int MAX_TEMPLATES = 200;
    private static final int RACE_ROUNDS = 50;
    private static final int RACERS = 2;

    @Autowired
    private RestTestClient restTestClient;

    @Autowired
    private TemplateService templateService;

    @Autowired
    private JdbcClient jdbcClient;

    @BeforeEach
    void truncateTables() {
        jdbcClient.sql("TRUNCATE TABLE task_templates").update();
    }

    @Test
    void createListDeleteRoundTrip() {
        var beta = create(new TemplateRequest("beta", "do b", RunPriority.HIGH,
                List.of("bug", "ui")));
        var alpha = create(new TemplateRequest("alpha", "do a", null, null));

        assertThat(alpha.priority()).isEqualTo(RunPriority.NORMAL);
        assertThat(alpha.tags()).isEmpty();
        assertThat(beta.priority()).isEqualTo(RunPriority.HIGH);
        assertThat(beta.tags()).containsExactly("bug", "ui");
        assertThat(list()).containsExactly(alpha, beta);

        delete(alpha.id()).expectStatus().isNoContent();

        assertThat(list()).containsExactly(beta);
    }

    @Test
    void createReturnsTheTemplateLocation() {
        var result = post(new TemplateRequest("n", "t", null, null))
                .expectStatus().isCreated()
                .returnResult(TemplateResponse.class);

        assertThat(result.getResponseHeaders().getLocation().getPath())
                .isEqualTo(TEMPLATES + "/" + result.getResponseBody().id());
    }

    @Test
    void templatePathIsNotParsedAsRunId() {
        restTestClient.get()
                .uri(TEMPLATES)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .json("{\"templates\":[]}");
    }

    @Test
    void takenNameReturnsConflict() {
        create(new TemplateRequest("n", "first", null, null));

        post(new TemplateRequest("n", "second", null, null))
                .expectStatus().isEqualTo(HttpStatus.CONFLICT)
                .expectBody()
                .jsonPath("$.type").isEqualTo("urn:agent-runner:problem:template-name-taken");
        assertThat(list()).extracting(TemplateResponse::task).containsExactly("first");
    }

    @Test
    void concurrentSameNameCreatesOneTemplate() throws Exception {
        try (var executor = Executors.newFixedThreadPool(RACERS)) {
            for (var round = 0; round < RACE_ROUNDS; round++) {
                var name = "race-" + round;
                var startingGun = new CountDownLatch(1);
                var racers = IntStream.range(0, RACERS)
                        .mapToObj((i) -> executor.submit(createAfter(startingGun, name)))
                        .toList();
                startingGun.countDown();

                var statuses = List.of(racers.get(0).get(), racers.get(1).get());

                assertThat(statuses).as(name)
                        .containsExactlyInAnyOrder(HttpStatus.CREATED, HttpStatus.CONFLICT);
            }
        }
        assertThat(list()).hasSize(RACE_ROUNDS);
    }

    @Test
    void deletingTwiceReturnsNotFound() {
        var template = create(new TemplateRequest("n", "t", null, null));

        delete(template.id()).expectStatus().isNoContent();
        delete(template.id()).expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.type").isEqualTo("urn:agent-runner:problem:template-not-found");
    }

    @Test
    void createBeyondLimitReturnsConflict() {
        jdbcClient.sql("INSERT INTO task_templates (name, task) "
                + "SELECT 'n' || i, 't' FROM generate_series(2, :max) AS i")
                .param("max", MAX_TEMPLATES)
                .update();

        create(new TemplateRequest("the last one", "t", null, null));
        post(new TemplateRequest("one too many", "t", null, null))
                .expectStatus().isEqualTo(HttpStatus.CONFLICT)
                .expectBody()
                .jsonPath("$.type")
                .isEqualTo("urn:agent-runner:problem:template-limit-reached");
    }

    @Test
    void crossOriginTemplatePostIsForbidden() {
        restTestClient.post()
                .uri(TEMPLATES)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .header(HttpHeaders.ORIGIN, OTHER_ORIGIN)
                .body(new TemplateRequest("n", "t", null, null))
                .exchange()
                .expectStatus().isForbidden();

        assertThat(list()).isEmpty();
    }

    @Test
    void crossOriginTemplateDeleteIsForbidden() {
        var template = create(new TemplateRequest("n", "t", null, null));

        restTestClient.delete()
                .uri(TEMPLATES + "/{id}", template.id())
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .header(HttpHeaders.ORIGIN, OTHER_ORIGIN)
                .exchange()
                .expectStatus().isForbidden();

        assertThat(list()).containsExactly(template);
    }

    @Test
    void workerKeyCannotManageTemplates() {
        restTestClient.post()
                .uri(TEMPLATES)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.workerAuthorization("worker-1"))
                .body(new TemplateRequest("n", "t", null, null))
                .exchange()
                .expectStatus().isForbidden()
                .expectBody()
                .jsonPath("$.type").isEqualTo("urn:agent-runner:problem:forbidden");
    }

    private Callable<HttpStatus> createAfter(final CountDownLatch startingGun,
            final String name) {
        return () -> {
            startingGun.await();
            try {
                templateService.create(name, "t", RunPriority.NORMAL, List.of());

                return HttpStatus.CREATED;
            } catch (TemplateNameTakenException e) {
                return HttpStatus.CONFLICT;
            }
        };
    }

    private TemplateResponse create(final TemplateRequest request) {
        return post(request)
                .expectStatus().isCreated()
                .expectBody(TemplateResponse.class)
                .returnResult()
                .getResponseBody();
    }

    private RestTestClient.ResponseSpec post(final TemplateRequest request) {
        return restTestClient.post()
                .uri(TEMPLATES)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .body(request)
                .exchange();
    }

    private RestTestClient.ResponseSpec delete(final UUID templateId) {
        return restTestClient.delete()
                .uri(TEMPLATES + "/{id}", templateId)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange();
    }

    private List<TemplateResponse> list() {
        return restTestClient.get()
                .uri(TEMPLATES)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isOk()
                .expectBody(TemplateListResponse.class)
                .returnResult()
                .getResponseBody()
                .templates();
    }
}
