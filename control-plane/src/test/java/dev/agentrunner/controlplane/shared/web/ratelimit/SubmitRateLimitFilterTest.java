package dev.agentrunner.controlplane.shared.web.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import dev.agentrunner.controlplane.auth.ApiPrincipal;
import dev.agentrunner.controlplane.auth.ClientPrincipal;
import dev.agentrunner.controlplane.auth.WorkerPrincipal;
import dev.agentrunner.controlplane.shared.web.handler.ProblemDetailsWriter;
import jakarta.servlet.ServletException;
import tools.jackson.databind.json.JsonMapper;

class SubmitRateLimitFilterTest {

    private static final String RUNS_PATH = "/api/v1/runs";
    private static final int PER_MINUTE = 60;
    private static final String RATE_LIMITED_TYPE = "urn:agent-runner:problem:rate-limited";

    private final JsonMapper jsonMapper = JsonMapper.builder().build();
    private final SubmitRateLimiter limiter = new SubmitRateLimiter(
            new RateLimitProperties(PER_MINUTE), new AtomicLong()::get);
    private final SubmitRateLimitFilter filter = new SubmitRateLimitFilter(limiter,
            new ProblemDetailsWriter(jsonMapper));
    private final MockHttpServletResponse response = new MockHttpServletResponse();
    private final MockFilterChain chain = new MockFilterChain();

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void aRequestWithATokenReachesTheChain() throws Exception {
        authenticate(new ClientPrincipal("dashboard"));

        filter.doFilter(new MockHttpServletRequest("POST", RUNS_PATH), response, chain);

        assertThat(chain.getRequest()).isNotNull();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void onlyPostRunsIsLimited() throws Exception {
        authenticate(new ClientPrincipal("dashboard"));
        emptyBucket("dashboard");

        var list = new MockFilterChain();
        filter.doFilter(new MockHttpServletRequest("GET", RUNS_PATH), response, list);
        var decision = new MockFilterChain();
        filter.doFilter(new MockHttpServletRequest("POST", RUNS_PATH + "/1234/decision"),
                response, decision);

        assertThat(list.getRequest()).isNotNull();
        assertThat(decision.getRequest()).isNotNull();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void refusalWrites429ProblemWithRetryAfter() throws Exception {
        authenticate(new ClientPrincipal("dashboard"));
        emptyBucket("dashboard");

        filter.doFilter(new MockHttpServletRequest("POST", RUNS_PATH), response, chain);

        var body = jsonMapper.readTree(response.getContentAsString());
        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("1");
        assertThat(response.getContentType()).isEqualTo("application/problem+json");
        assertThat(body.get("type").asString()).isEqualTo(RATE_LIMITED_TYPE);
        assertThat(body.get("detail").asString()).isEqualTo("Too many submissions; retry later");
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void retryIsRateLimited() throws Exception {
        authenticate(new ClientPrincipal("dashboard"));
        emptyBucket("dashboard");

        filter.doFilter(
                new MockHttpServletRequest("POST", RUNS_PATH + "/" + UUID.randomUUID() + "/retry"),
                response, chain);

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void percentEncodedPathIsStillLimited() throws Exception {
        authenticate(new ClientPrincipal("dashboard"));
        emptyBucket("dashboard");
        var request = new MockHttpServletRequest("POST", "/api/v1/%72uns");
        request.setServletPath(RUNS_PATH);

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void theBucketBelongsToTheAuthenticatedClient() throws Exception {
        emptyBucket("dashboard");
        authenticate(new ClientPrincipal("other"));

        filter.doFilter(new MockHttpServletRequest("POST", RUNS_PATH), response, chain);

        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    void aRequestWithoutAClientPrincipalFailsLoudly() {
        assertThatThrownBy(() -> filter.doFilter(new MockHttpServletRequest("POST", RUNS_PATH),
                response, chain)).isInstanceOf(IllegalStateException.class);
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void aWorkerPrincipalFailsLoudly() {
        authenticate(new WorkerPrincipal("worker-1"));

        assertThatThrownBy(() -> filter.doFilter(new MockHttpServletRequest("POST", RUNS_PATH),
                response, chain)).isInstanceOf(IllegalStateException.class);
        assertThat(chain.getRequest()).isNull();
    }

    private void emptyBucket(final String client) {
        IntStream.range(0, PER_MINUTE).forEach((i) -> limiter.tryAcquire(client));
    }

    private static void authenticate(final ApiPrincipal principal) {
        var authentication = UsernamePasswordAuthenticationToken.authenticated(principal, null,
                List.of(new SimpleGrantedAuthority("ROLE_CLIENT")));
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }
}
