package dev.agentrunner.controlplane.shared.web.ratelimit;

import java.io.IOException;

import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import dev.agentrunner.controlplane.auth.ClientPrincipal;
import dev.agentrunner.controlplane.shared.web.handler.ProblemDetailsWriter;
import dev.agentrunner.controlplane.shared.web.header.RetryAfter;
import dev.agentrunner.controlplane.shared.web.model.ProblemType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

// Rate-limits POST /api/v1/runs and POST /api/v1/runs/{runId}/retry. Never a @Component, like
// ApiKeyAuthenticationFilter: Boot would also register a bean-typed filter for every path. SecurityConfig creates it with new and places it after authorization, so
// only authorized clients spend tokens. It runs before body parsing, validation and the
// idempotency lookup, so replays and invalid bodies count too.
public class SubmitRateLimitFilter extends OncePerRequestFilter {

    // The matcher authorizeHttpRequests and MVC use, on the decoded path: POST /api/v1/%72uns
    // reaches RunController.createRun, so comparing getRequestURI() would let it through.
    // Both POST /api/v1/runs and POST /api/v1/runs/{runId}/retry create a run, so they spend from
    // the client's one bucket.
    private static final RequestMatcher SUBMIT_MATCHER = new OrRequestMatcher(
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/runs"),
            PathPatternRequestMatcher.withDefaults()
                    .matcher(HttpMethod.POST, "/api/v1/runs/{runId}/retry"));
    private static final String RATE_LIMITED_DETAIL = "Too many submissions; retry later";

    private final SubmitRateLimiter limiter;
    private final ProblemDetailsWriter problemWriter;

    public SubmitRateLimitFilter(final SubmitRateLimiter limiter,
            final ProblemDetailsWriter problemWriter) {
        this.limiter = limiter;
        this.problemWriter = problemWriter;
    }

    @Override
    protected boolean shouldNotFilter(final HttpServletRequest request) {
        return !SUBMIT_MATCHER.matches(request);
    }

    @Override
    protected void doFilterInternal(final HttpServletRequest request,
            final HttpServletResponse response, final FilterChain chain)
            throws ServletException, IOException {
        var refusal = limiter.tryAcquire(clientName());
        if (refusal.isPresent()) {
            // Before write: Jackson closes the output stream, which commits the response.
            response.setHeader("Retry-After", RetryAfter.headerValue(refusal.get()));
            problemWriter.write(request, response, HttpStatus.TOO_MANY_REQUESTS,
                    ProblemType.RATE_LIMITED, RATE_LIMITED_DETAIL);

            return;
        }

        chain.doFilter(request, response);
    }

    // Authorization already required ROLE_CLIENT here, which only a ClientPrincipal gets. Anything
    // else means the chain changed, and passing it through would mean no limit at all.
    private static String clientName() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null
                && authentication.getPrincipal() instanceof ClientPrincipal client) {
            return client.name();
        }

        throw new IllegalStateException("The submit rate limit needs an authenticated client");
    }
}
