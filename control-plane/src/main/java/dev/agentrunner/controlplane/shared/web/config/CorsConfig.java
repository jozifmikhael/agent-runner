package dev.agentrunner.controlplane.shared.web.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

// Only the client API is meant for browsers; workers are never called from one, so their
// /api/v1/workers/** paths get no CORS mapping.
@Configuration
public class CorsConfig implements WebMvcConfigurer {

    private static final String CLIENT_API_PATTERN = "/api/v1/runs/**";
    private static final String TEMPLATES_PATTERN = "/api/v1/runs/templates/**";
    private static final String[] ALLOWED_METHODS = { "GET", "POST" };
    private static final String[] TEMPLATES_ALLOWED_METHODS = { "GET", "POST", "DELETE" };
    private static final String[] ALLOWED_HEADERS = { "Content-Type", "Idempotency-Key",
            "Authorization" };
    private static final String[] EXPOSED_HEADERS = { "Location", "Retry-After" };

    private final CorsProperties corsProperties;

    public CorsConfig(final CorsProperties corsProperties) {
        this.corsProperties = corsProperties;
    }

    // The first matching mapping wins, so the narrower one is added first. Only templates can be
    // deleted; a run never can, so DELETE stays refused on every other path.
    @Override
    public void addCorsMappings(final CorsRegistry registry) {
        addMapping(registry, TEMPLATES_PATTERN, TEMPLATES_ALLOWED_METHODS);
        addMapping(registry, CLIENT_API_PATTERN, ALLOWED_METHODS);
    }

    // Origins are always set explicitly, even when empty: a CorsRegistration that never calls
    // allowedOrigins starts from the permissive defaults and allows every origin.
    private void addMapping(final CorsRegistry registry, final String pattern,
            final String[] methods) {
        registry.addMapping(pattern)
                .allowedOrigins(corsProperties.allowedOrigins().toArray(String[]::new))
                .allowedMethods(methods)
                .allowedHeaders(ALLOWED_HEADERS)
                .exposedHeaders(EXPOSED_HEADERS);
    }
}
