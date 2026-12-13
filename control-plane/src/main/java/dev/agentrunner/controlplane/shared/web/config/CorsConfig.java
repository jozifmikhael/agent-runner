package dev.agentrunner.controlplane.shared.web.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

// Only the client API is meant for browsers; workers are never called from one, so their
// /api/v1/workers/** paths get no CORS mapping.
@Configuration
public class CorsConfig implements WebMvcConfigurer {

    private static final String CLIENT_API_PATTERN = "/api/v1/runs/**";
    private static final String[] ALLOWED_METHODS = { "GET", "POST" };
    private static final String[] ALLOWED_HEADERS = { "Content-Type", "Idempotency-Key",
            "Authorization" };
    private static final String[] EXPOSED_HEADERS = { "Location", "Retry-After" };

    private final CorsProperties corsProperties;

    public CorsConfig(final CorsProperties corsProperties) {
        this.corsProperties = corsProperties;
    }

    // Always set explicitly, even when empty: a CorsRegistration that never calls allowedOrigins
    // starts from the permissive defaults and allows every origin.
    @Override
    public void addCorsMappings(final CorsRegistry registry) {
        registry.addMapping(CLIENT_API_PATTERN)
                .allowedOrigins(corsProperties.allowedOrigins().toArray(String[]::new))
                .allowedMethods(ALLOWED_METHODS)
                .allowedHeaders(ALLOWED_HEADERS)
                .exposedHeaders(EXPOSED_HEADERS);
    }
}
