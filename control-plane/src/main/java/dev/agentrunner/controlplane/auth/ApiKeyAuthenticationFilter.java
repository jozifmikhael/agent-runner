package dev.agentrunner.controlplane.auth;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.RequestAttributeSecurityContextRepository;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

// Never a @Component: Boot would also register a bean-typed filter for every path, including
// the ones outside the /api/v1 chain. SecurityConfig creates it with new, for that chain only.
// It only authenticates; refusing is the authorization rules' job, so a request with a bad key
// simply stays anonymous.
public class ApiKeyAuthenticationFilter extends OncePerRequestFilter {

    private static final String BEARER_PREFIX = "Bearer ";
    private static final int MAX_HEADER_LENGTH = 256;
    private static final String CLIENT_ROLE = "ROLE_CLIENT";
    private static final String WORKER_ROLE = "ROLE_WORKER";

    private final ApiKeyRegistry registry;
    private final RequestAttributeSecurityContextRepository securityContextRepository =
            new RequestAttributeSecurityContextRepository();

    public ApiKeyAuthenticationFilter(final ApiKeyRegistry registry) {
        this.registry = registry;
    }

    @Override
    protected void doFilterInternal(final HttpServletRequest request,
            final HttpServletResponse response, final FilterChain chain)
            throws ServletException, IOException {
        bearerKey(request.getHeader("Authorization"))
                .flatMap(registry::resolve)
                .ifPresent((principal) -> authenticate(principal, request, response));

        chain.doFilter(request, response);
    }

    // Anything that is not a well-formed key is dropped before hashing, so a hostile header
    // costs no digest.
    private static Optional<String> bearerKey(final String header) {
        if (header == null || header.length() > MAX_HEADER_LENGTH
                || !header.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            return Optional.empty();
        }
        var key = header.substring(BEARER_PREFIX.length());

        return ApiKeys.hasValidFormat(key) ? Optional.of(key) : Optional.empty();
    }

    // Saved to the request, not a session: async dispatches (the SSE stream) read it back from
    // there.
    private void authenticate(final ApiPrincipal principal, final HttpServletRequest request,
            final HttpServletResponse response) {
        var authentication = UsernamePasswordAuthenticationToken.authenticated(principal, null,
                List.of(new SimpleGrantedAuthority(role(principal))));
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authentication);
        SecurityContextHolder.setContext(context);
        securityContextRepository.saveContext(context, request, response);
    }

    private static String role(final ApiPrincipal principal) {
        return switch (principal) {
            case ClientPrincipal client -> CLIENT_ROLE;
            case WorkerPrincipal worker -> WORKER_ROLE;
        };
    }
}
