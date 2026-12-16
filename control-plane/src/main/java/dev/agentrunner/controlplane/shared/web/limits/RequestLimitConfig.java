package dev.agentrunner.controlplane.shared.web.limits;

import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

import dev.agentrunner.controlplane.shared.web.handler.ProblemDetailsWriter;

@Configuration
public class RequestLimitConfig {

    // Before every filter that can read a body: Boot's FormContentFilter
    // (OrderedFormContentFilter.DEFAULT_ORDER, -9900, on by default) buffers a whole PUT, PATCH or
    // DELETE form body with no limit, on any path, and springSecurityFilterChain is at -100. After
    // CharacterEncodingFilter (HIGHEST_PRECEDENCE) and the http.server.requests observation
    // filter (HIGHEST_PRECEDENCE + 1), so a refused request is still measured and traced.
    static final int FILTER_ORDER = Ordered.HIGHEST_PRECEDENCE + 2;

    // Every path on the API port; the actuator has its own port and server.
    @Bean
    public FilterRegistrationBean<RequestSizeLimitFilter> requestSizeLimitFilterRegistration(
            final RequestLimitProperties properties, final ProblemDetailsWriter problemWriter) {
        var registration = new FilterRegistrationBean<>(
                new RequestSizeLimitFilter(properties, problemWriter));
        registration.addUrlPatterns("/*");
        registration.setOrder(FILTER_ORDER);

        return registration;
    }
}
