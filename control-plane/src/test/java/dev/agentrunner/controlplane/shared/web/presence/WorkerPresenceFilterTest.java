package dev.agentrunner.controlplane.shared.web.presence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import dev.agentrunner.controlplane.auth.ApiPrincipal;
import dev.agentrunner.controlplane.auth.ClientPrincipal;
import dev.agentrunner.controlplane.auth.WorkerPrincipal;
import dev.agentrunner.controlplane.run.service.WorkerStatusService;
import dev.agentrunner.controlplane.shared.web.handler.ProblemDetailsWriter;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(OutputCaptureExtension.class)
class WorkerPresenceFilterTest {

    private static final String CLAIM_PATH = "/api/v1/workers/worker-1/claims";
    private static final String WORKERS_LIST_PATH = "/api/v1/runs/workers";
    private static final String INTERNAL_ERROR_TYPE = "urn:agent-runner:problem:internal-error";

    private final JsonMapper jsonMapper = JsonMapper.builder().build();
    private final WorkerStatusService service = mock(WorkerStatusService.class);
    private final WorkerPresenceFilter filter = new WorkerPresenceFilter(service,
            new ProblemDetailsWriter(jsonMapper));
    private final MockHttpServletResponse response = new MockHttpServletResponse();
    private final MockFilterChain chain = new MockFilterChain();

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void workerRequestTouchesPrincipalIdAndContinues() throws Exception {
        authenticate(new WorkerPrincipal("worker-1"), "ROLE_WORKER");

        filter.doFilter(new MockHttpServletRequest("POST", CLAIM_PATH), response, chain);

        verify(service).touch("worker-1");
        assertThat(chain.getRequest()).isNotNull();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void clientPathIsNotTouched() throws Exception {
        authenticate(new ClientPrincipal("dashboard"), "ROLE_CLIENT");

        filter.doFilter(new MockHttpServletRequest("GET", WORKERS_LIST_PATH), response, chain);

        verify(service, never()).touch(anyString());
        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    void nonWorkerPrincipalThrows() {
        authenticate(new ClientPrincipal("dashboard"), "ROLE_CLIENT");

        assertThatThrownBy(() -> filter.doFilter(new MockHttpServletRequest("POST", CLAIM_PATH),
                response, chain))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Worker presence needs an authenticated worker");
        verify(service, never()).touch(anyString());
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void databaseFailureAnswers500ProblemAndStopsTheChain(final CapturedOutput output)
            throws Exception {
        authenticate(new WorkerPrincipal("worker-1"), "ROLE_WORKER");
        doThrow(new DataAccessResourceFailureException("jdbc:postgresql://secret-host down"))
                .when(service).touch("worker-1");

        filter.doFilter(new MockHttpServletRequest("POST", CLAIM_PATH), response, chain);

        var body = jsonMapper.readTree(response.getContentAsString());
        assertThat(response.getStatus()).isEqualTo(500);
        assertThat(response.getContentType()).isEqualTo("application/problem+json");
        assertThat(body.get("type").asString()).isEqualTo(INTERNAL_ERROR_TYPE);
        assertThat(body.get("detail").asString()).isEqualTo("An error occurred");
        assertThat(chain.getRequest()).isNull();
        assertThat(output).contains("Worker presence touch failed for worker-1: "
                + "DataAccessResourceFailureException")
                .doesNotContain("secret-host");
    }

    private static void authenticate(final ApiPrincipal principal, final String role) {
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(principal, null,
                        List.of(new SimpleGrantedAuthority(role))));
    }
}
