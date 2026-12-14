package dev.agentrunner.controlplane.shared.web.limits;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.util.unit.DataSize;

import dev.agentrunner.controlplane.shared.web.handler.ProblemDetailsWriter;
import tools.jackson.databind.json.JsonMapper;

class RequestSizeLimitFilterTest {

    private static final int MAX_BYTES = 1_048_576;

    private final JsonMapper jsonMapper = JsonMapper.builder().build();
    private final RequestSizeLimitFilter filter = new RequestSizeLimitFilter(
            new RequestLimitProperties(DataSize.ofBytes(MAX_BYTES)),
            new ProblemDetailsWriter(jsonMapper));
    private final MockHttpServletResponse response = new MockHttpServletResponse();
    private final MockFilterChain chain = new MockFilterChain();

    @Test
    void contentLengthOverLimitIs413() throws Exception {
        var request = postWithBody(MAX_BYTES + 1);

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(response.getHeader("Connection")).isEqualTo("close");
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void contentLengthAtLimitPasses() throws Exception {
        var request = postWithBody(MAX_BYTES);

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    void transferEncodingIs411() throws Exception {
        var request = new MockHttpServletRequest("POST", "/api/v1/runs");
        request.addHeader("Transfer-Encoding", "chunked");

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(411);
        assertThat(response.getHeader("Connection")).isEqualTo("close");
        assertThat(jsonMapper.readTree(response.getContentAsString()).get("type").asString())
                .isEqualTo("urn:agent-runner:problem:length-required");
        assertThat(jsonMapper.readTree(response.getContentAsString()).get("detail").asString())
                .isEqualTo("Content-Length is required");
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void noBodyPasses() throws Exception {
        filter.doFilter(new MockHttpServletRequest("GET", "/api/v1/runs"), response, chain);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    void problemBodyHasType() throws Exception {
        filter.doFilter(postWithBody(MAX_BYTES + 1), response, chain);

        var body = jsonMapper.readTree(response.getContentAsString());
        assertThat(response.getContentType()).isEqualTo("application/problem+json");
        assertThat(body.get("type").asString())
                .isEqualTo("urn:agent-runner:problem:payload-too-large");
        assertThat(body.get("detail").asString()).isEqualTo("Request body exceeds 1048576 bytes");
    }

    private static MockHttpServletRequest postWithBody(final int length) {
        var request = new MockHttpServletRequest("POST", "/api/v1/runs");
        request.setContent(new byte[length]);

        return request;
    }
}
