package dev.agentrunner.controlplane.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;

class WorkerPathAuthorizationManagerTest {

    private final WorkerPathAuthorizationManager manager = new WorkerPathAuthorizationManager();

    @Test
    void grantsMatchingWorker() {
        assertThat(isGranted(new WorkerPrincipal("worker-1"), "worker-1")).isTrue();
    }

    @Test
    void deniesOtherWorker() {
        assertThat(isGranted(new WorkerPrincipal("worker-2"), "worker-1")).isFalse();
    }

    @Test
    void deniesClientPrincipal() {
        assertThat(isGranted(new ClientPrincipal("worker-1"), "worker-1")).isFalse();
    }

    @Test
    void deniesCaseVariant() {
        assertThat(isGranted(new WorkerPrincipal("Worker-1"), "worker-1")).isFalse();
    }

    private boolean isGranted(final ApiPrincipal principal, final String pathWorkerId) {
        Authentication authentication = UsernamePasswordAuthenticationToken
                .authenticated(principal, null, List.of());
        var context = new RequestAuthorizationContext(new MockHttpServletRequest(),
                Map.of("workerId", pathWorkerId));

        return manager.authorize(() -> authentication, context).isGranted();
    }
}
