package dev.agentrunner.controlplane.shared.web.handler;

import java.io.IOException;
import java.util.LinkedHashMap;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;

import dev.agentrunner.controlplane.shared.web.model.ProblemType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

// For errors raised in the servlet filter chain, before MVC and GlobalExceptionHandler can run.
@Component
public class ProblemDetailsWriter {

    private final JsonMapper jsonMapper;

    public ProblemDetailsWriter(final JsonMapper jsonMapper) {
        this.jsonMapper = jsonMapper;
    }

    public void write(final HttpServletRequest request, final HttpServletResponse response,
            final HttpStatus status, final ProblemType type, final String detail)
            throws IOException {
        var body = new LinkedHashMap<String, Object>();
        body.put("type", type.uri().toString());
        body.put("title", status.getReasonPhrase());
        body.put("status", status.value());
        body.put("detail", detail);
        body.put("instance", request.getRequestURI());

        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        jsonMapper.writeValue(response.getOutputStream(), body);
    }
}
