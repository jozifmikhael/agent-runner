package dev.agentrunner.controlplane.auth;

import static org.springframework.security.config.Customizer.withDefaults;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.security.autoconfigure.actuate.web.servlet.EndpointRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;

import dev.agentrunner.controlplane.run.service.WorkerStatusService;
import dev.agentrunner.controlplane.shared.web.handler.ProblemDetailsWriter;
import dev.agentrunner.controlplane.shared.web.model.ProblemType;
import dev.agentrunner.controlplane.shared.web.presence.WorkerPresenceFilter;
import dev.agentrunner.controlplane.shared.web.ratelimit.SubmitRateLimitFilter;
import dev.agentrunner.controlplane.shared.web.ratelimit.SubmitRateLimiter;
import jakarta.servlet.DispatcherType;

// Three chains, so each kind of path has exactly one answer to "who may call this":
// the API needs a key, the actuator is protected by its own bind address, and everything else is
// closed. @EnableWebSecurity here (Boot's own backs off in the app) lets a test slice that
// imports this class get an HttpSecurity. Servlet only: a test that starts the application with
// no web environment has no MVC and no CORS source for the chain to use.
@Configuration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@EnableWebSecurity
public class SecurityConfig {

    private static final String API_PATTERN = "/api/v1/**";
    private static final String CLIENT_ROLE = "CLIENT";
    private static final String CHALLENGE = "Bearer realm=\"agent-runner\"";
    private static final String UNAUTHENTICATED_DETAIL = "A valid API key is required";
    private static final String FORBIDDEN_DETAIL = "This key may not call this endpoint";

    @Bean
    @Order(1)
    public SecurityFilterChain apiFilterChain(final HttpSecurity http,
            final ApiKeyRegistry registry, final ProblemDetailsWriter problemWriter,
            final SubmitRateLimiter submitRateLimiter,
            final WorkerStatusService workerStatusService) throws Exception {
        stateless(http)
                .securityMatcher(API_PATTERN)
                // So CorsConfig still answers preflights, which carry no key, before auth.
                .cors(withDefaults())
                .addFilterBefore(new ApiKeyAuthenticationFilter(registry),
                        AnonymousAuthenticationFilter.class)
                // After authorization, so only authorized clients spend tokens.
                .addFilterAfter(new SubmitRateLimitFilter(submitRateLimiter, problemWriter),
                        AuthorizationFilter.class)
                // After authorization too: a refused request is not a sign of life.
                .addFilterAfter(new WorkerPresenceFilter(workerStatusService, problemWriter),
                        AuthorizationFilter.class)
                .exceptionHandling((exceptions) -> exceptions
                        .authenticationEntryPoint((request, response, exception) -> {
                            response.setHeader("WWW-Authenticate", CHALLENGE);
                            problemWriter.write(request, response, HttpStatus.UNAUTHORIZED,
                                    ProblemType.UNAUTHENTICATED, UNAUTHENTICATED_DETAIL);
                        })
                        .accessDeniedHandler((request, response, exception) -> problemWriter
                                .write(request, response, HttpStatus.FORBIDDEN,
                                        ProblemType.FORBIDDEN, FORBIDDEN_DETAIL)))
                .authorizeHttpRequests((requests) -> requests
                        // The SSE stream's REQUEST dispatch was already authorized.
                        .dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR)
                        .permitAll()
                        .requestMatchers("/api/v1/runs", "/api/v1/runs/**")
                        .hasRole(CLIENT_ROLE)
                        .requestMatchers("/api/v1/workers/{workerId}/**")
                        .access(new WorkerPathAuthorizationManager())
                        .anyRequest()
                        .denyAll());

        return http.build();
    }

    // Reachable only on the management port, whose bind address is the protection.
    @Bean
    @Order(2)
    public SecurityFilterChain actuatorFilterChain(final HttpSecurity http) throws Exception {
        http.securityMatcher(EndpointRequest.toAnyEndpoint())
                .authorizeHttpRequests((requests) -> requests.anyRequest().permitAll());

        return http.build();
    }

    // A path nobody listed answers 404 with no body, so the API port does not reveal what
    // exists outside /api/v1.
    @Bean
    @Order(3)
    public SecurityFilterChain defaultFilterChain(final HttpSecurity http) throws Exception {
        stateless(http)
                .exceptionHandling((exceptions) -> exceptions
                        .authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.NOT_FOUND)))
                .authorizeHttpRequests((requests) -> requests
                        .requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html",
                                "/error")
                        .permitAll()
                        .anyRequest()
                        .denyAll());

        return http.build();
    }

    private static HttpSecurity stateless(final HttpSecurity http) throws Exception {
        // No cookie or session carries a credential; the dashboard proxy's key is guarded by CORS
        // refusing a foreign Origin (CorsConfigTest).
        return http
                .csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement((session) -> session
                        .sessionCreationPolicy(SessionCreationPolicy.STATELESS));
    }
}
