package dev.agentrunner.controlplane.shared.web.presence;

import java.io.IOException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import dev.agentrunner.controlplane.auth.WorkerPrincipal;
import dev.agentrunner.controlplane.run.service.WorkerStatusService;
import dev.agentrunner.controlplane.shared.web.handler.ProblemDetailsWriter;
import dev.agentrunner.controlplane.shared.web.model.ProblemType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

// Records that a worker was seen, on every authorized request it makes (claims, heartbeats,
// events, completions), whatever status the request ends with. Never a @Component, like
// SubmitRateLimitFilter: SecurityConfig creates it with new and places it after authorization,
// so a refused request records nothing. A filter exception never reaches GlobalExceptionHandler,
// so a failed touch is answered here.
public class WorkerPresenceFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(WorkerPresenceFilter.class);

    private static final RequestMatcher WORKER_MATCHER = PathPatternRequestMatcher.withDefaults()
            .matcher("/api/v1/workers/{workerId}/**");
    private static final String UNEXPECTED_DETAIL = "An error occurred";

    private final WorkerStatusService workerStatusService;
    private final ProblemDetailsWriter problemWriter;

    public WorkerPresenceFilter(final WorkerStatusService workerStatusService,
            final ProblemDetailsWriter problemWriter) {
        this.workerStatusService = workerStatusService;
        this.problemWriter = problemWriter;
    }

    @Override
    protected boolean shouldNotFilter(final HttpServletRequest request) {
        return !WORKER_MATCHER.matches(request);
    }

    @Override
    protected void doFilterInternal(final HttpServletRequest request,
            final HttpServletResponse response, final FilterChain chain)
            throws ServletException, IOException {
        var workerId = workerId();
        try {
            workerStatusService.touch(workerId);
        } catch (DataAccessException exception) {
            // Id and class only, like GlobalExceptionHandler's log of the unexpected: the message
            // of a data access failure can carry SQL.
            log.error("Worker presence touch failed for {}: {}", workerId,
                    exception.getClass().getSimpleName());
            problemWriter.write(request, response, HttpStatus.INTERNAL_SERVER_ERROR,
                    ProblemType.INTERNAL_ERROR, UNEXPECTED_DETAIL);

            return;
        }

        chain.doFilter(request, response);
    }

    // The authenticated id, never the path's: authorization already tied the two together, and
    // the principal is what config validated. Anything but a worker here means the chain changed.
    private static String workerId() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null
                && authentication.getPrincipal() instanceof WorkerPrincipal worker) {
            return worker.workerId();
        }

        throw new IllegalStateException("Worker presence needs an authenticated worker");
    }
}
