package dev.agentrunner.controlplane.auth;

import java.util.function.Supplier;

import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.authorization.AuthorizationResult;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;

// A worker key is valid only for its own id in the path: this is what makes the worker id an
// authenticated identity instead of an assertion.
public class WorkerPathAuthorizationManager
        implements AuthorizationManager<RequestAuthorizationContext> {

    private static final String WORKER_ID_VARIABLE = "workerId";

    @Override
    public AuthorizationResult authorize(final Supplier<? extends Authentication> authentication,
            final RequestAuthorizationContext context) {
        var pathWorkerId = context.getVariables().get(WORKER_ID_VARIABLE);
        var principal = authentication.get() == null ? null : authentication.get().getPrincipal();
        var granted = principal instanceof WorkerPrincipal worker
                && worker.workerId().equals(pathWorkerId);

        return new AuthorizationDecision(granted);
    }
}
