package dev.agentrunner.controlplane.shared.web.limits;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.servlet.filter.OrderedFormContentFilter;
import org.springframework.util.unit.DataSize;

import dev.agentrunner.controlplane.shared.web.handler.ProblemDetailsWriter;
import tools.jackson.databind.json.JsonMapper;

class RequestLimitConfigTest {

    private final RequestLimitConfig config = new RequestLimitConfig();

    @Test
    void runsBeforeFormContentFilter() {
        var registration = registration();

        assertThat(registration.getOrder()).isLessThan(OrderedFormContentFilter.DEFAULT_ORDER);
    }

    @Test
    void coversEveryPath() {
        assertThat(registration().getUrlPatterns()).containsExactly("/*");
    }

    private FilterRegistrationBean<RequestSizeLimitFilter> registration() {
        return config.requestSizeLimitFilterRegistration(
                new RequestLimitProperties(DataSize.ofMegabytes(1)),
                new ProblemDetailsWriter(JsonMapper.builder().build()));
    }
}
