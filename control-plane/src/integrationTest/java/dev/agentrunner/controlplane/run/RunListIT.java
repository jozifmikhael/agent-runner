package dev.agentrunner.controlplane.run;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient;

import dev.agentrunner.controlplane.run.dto.RunPageResponse;
import dev.agentrunner.controlplane.run.dto.RunResponse;
import dev.agentrunner.controlplane.run.entity.RunStatus;
import dev.agentrunner.controlplane.run.repository.RunRepository;
import dev.agentrunner.controlplane.support.PostgresContainerConfig;
import dev.agentrunner.controlplane.support.TestApiKeys;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@Import(PostgresContainerConfig.class)
class RunListIT {

    private static final int PAGE_SIZE = 20;

    @Autowired
    private RestTestClient restTestClient;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private RunRepository runRepository;

    @BeforeEach
    void truncateRuns() {
        jdbcClient.sql("TRUNCATE TABLE run_events, runs").update();
    }

    @Test
    void pagingWalks45RunsInPagesOf20And20And5WithNoDuplicatesOrGapsWhileRunsAreInserted() {
        seedRunsSharingTimestampsInGroupsOfThree(45);
        var expectedIds = idsNewestFirst("");

        var firstPage = getPage("limit=20");
        runRepository.createRun("arrives between page one and two");
        var secondPage = getPage("limit=20&cursor=" + firstPage.nextCursor());
        runRepository.createRun("arrives between page two and three");
        var thirdPage = getPage("limit=20&cursor=" + secondPage.nextCursor());

        assertThat(List.of(firstPage.items().size(), secondPage.items().size(),
                thirdPage.items().size())).containsExactly(20, 20, 5);
        assertThat(thirdPage.nextCursor()).isNull();
        var walked = new ArrayList<UUID>();
        List.of(firstPage, secondPage, thirdPage)
                .forEach((page) -> page.items().forEach((run) -> walked.add(run.id())));
        assertThat(walked).containsExactlyElementsOf(expectedIds);
    }

    @Test
    void aFinalPageHoldingExactlyTheLimitHasNoNextCursor() {
        seedRunsSharingTimestampsInGroupsOfThree(PAGE_SIZE);

        var page = getPage("limit=20");

        assertThat(page.items()).hasSize(PAGE_SIZE);
        assertThat(page.nextCursor()).isNull();
    }

    @Test
    void theStatusFilterAndTheCursorWorkTogether() {
        seedAlternatingQueuedAndRunning(50);
        var expectedQueuedIds = idsNewestFirst("WHERE status = 'QUEUED'");

        var first = getPage("status=queued&limit=10");
        var second = getPage("status=queued&limit=10&cursor=" + first.nextCursor());
        var third = getPage("status=queued&limit=10&cursor=" + second.nextCursor());

        var walked = new ArrayList<UUID>();
        List.of(first, second, third)
                .forEach((page) -> page.items().forEach((run) -> walked.add(run.id())));
        assertThat(walked).containsExactlyElementsOf(expectedQueuedIds);
        assertThat(List.of(first, second, third))
                .flatExtracting(RunPageResponse::items)
                .extracting(RunResponse::status)
                .containsOnly(RunStatus.QUEUED);
        assertThat(third.items()).hasSize(5);
        assertThat(third.nextCursor()).isNull();
    }

    @Test
    void aMalformedCursorReturnsABadRequestProblemNamingTheCursor() {
        restTestClient.get()
                .uri("/api/v1/runs?cursor=not-a-cursor")
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.type").isEqualTo("urn:agent-runner:problem:validation-failed")
                .jsonPath("$.errors[0].field").isEqualTo("cursor");
    }

    @Test
    void aCursorWithATimestampOutsideTheAcceptedRangeReturnsABadRequestProblem() {
        var tampered = Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString("+300000-01-01T00:00:00Z|00000000-0000-0000-0000-000000000000"
                        .getBytes(StandardCharsets.UTF_8));

        restTestClient.get()
                .uri("/api/v1/runs?cursor=" + tampered)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.type").isEqualTo("urn:agent-runner:problem:validation-failed")
                .jsonPath("$.errors[0].field").isEqualTo("cursor");
    }

    @Test
    void anUnknownStatusReturnsABadRequestProblem() {
        restTestClient.get()
                .uri("/api/v1/runs?status=sleeping")
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.type").isEqualTo("urn:agent-runner:problem:validation-failed");
    }

    @Test
    void aMissingRunReturnsANotFoundProblemWithItsType() {
        restTestClient.get()
                .uri("/api/v1/runs/{runId}", UUID.randomUUID())
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.type").isEqualTo("urn:agent-runner:problem:run-not-found");
    }

    private RunPageResponse getPage(final String query) {
        return restTestClient.get()
                .uri("/api/v1/runs?" + query)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .exchange()
                .expectStatus().isOk()
                .expectBody(RunPageResponse.class)
                .returnResult()
                .getResponseBody();
    }

    // Groups of three share a created_at, so only the id tiebreak keeps the order total.
    private void seedRunsSharingTimestampsInGroupsOfThree(final int count) {
        jdbcClient.sql("""
                INSERT INTO runs (task, created_at)
                SELECT 'seed-' || n,
                    timestamptz '2020-01-01 00:00:00+00' + (n / 3) * interval '1 second'
                FROM generate_series(1, :count) AS n
                """)
                .param("count", count)
                .update();
    }

    private void seedAlternatingQueuedAndRunning(final int count) {
        jdbcClient.sql("""
                INSERT INTO runs (task, status, worker_id, claimed_at, lease_expires_at, attempt,
                    created_at)
                SELECT 'seed-' || n,
                    CASE WHEN n % 2 = 0 THEN 'QUEUED'::run_status ELSE 'RUNNING'::run_status END,
                    CASE WHEN n % 2 = 0 THEN NULL ELSE 'worker-1' END,
                    CASE WHEN n % 2 = 0 THEN NULL ELSE now() END,
                    CASE WHEN n % 2 = 0 THEN NULL ELSE now() + interval '1 hour' END,
                    CASE WHEN n % 2 = 0 THEN 0 ELSE 1 END,
                    timestamptz '2020-01-01 00:00:00+00' + (n / 3) * interval '1 second'
                FROM generate_series(1, :count) AS n
                """)
                .param("count", count)
                .update();
    }

    // The oracle: the database's own total order, independent of the keyset predicate.
    private List<UUID> idsNewestFirst(final String where) {
        return jdbcClient
                .sql("SELECT id FROM runs " + where + " ORDER BY created_at DESC, id DESC")
                .query(UUID.class)
                .list();
    }
}
