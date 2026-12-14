package dev.agentrunner.controlplane.shared.web.limits;

import java.io.IOException;

import org.springframework.http.HttpStatus;
import org.springframework.web.filter.OncePerRequestFilter;

import dev.agentrunner.controlplane.shared.web.handler.ProblemDetailsWriter;
import dev.agentrunner.controlplane.shared.web.model.ProblemType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

// Never a @Component: RequestLimitConfig registers it, first in line, so no body is read before
// the size is known. A declared Content-Length is refused outright; a chunked body has no
// declared length to check, and counting bytes would mean buffering it, so it is refused too.
public class RequestSizeLimitFilter extends OncePerRequestFilter {

    private static final String TRANSFER_ENCODING = "Transfer-Encoding";
    private static final String LENGTH_REQUIRED_DETAIL = "Content-Length is required";
    private static final String TOO_LARGE_DETAIL_FORMAT = "Request body exceeds %d bytes";

    private final long maxRequestBytes;
    private final ProblemDetailsWriter problemWriter;

    public RequestSizeLimitFilter(final RequestLimitProperties properties,
            final ProblemDetailsWriter problemWriter) {
        this.maxRequestBytes = properties.maxRequestBytes().toBytes();
        this.problemWriter = problemWriter;
    }

    @Override
    protected void doFilterInternal(final HttpServletRequest request,
            final HttpServletResponse response, final FilterChain chain)
            throws ServletException, IOException {
        if (request.getContentLengthLong() > maxRequestBytes) {
            refuse(request, response, HttpStatus.CONTENT_TOO_LARGE, ProblemType.PAYLOAD_TOO_LARGE,
                    TOO_LARGE_DETAIL_FORMAT.formatted(maxRequestBytes));
        } else if (request.getHeader(TRANSFER_ENCODING) != null) {
            refuse(request, response, HttpStatus.LENGTH_REQUIRED, ProblemType.LENGTH_REQUIRED,
                    LENGTH_REQUIRED_DETAIL);
        } else {
            chain.doFilter(request, response);
        }
    }

    // Close the connection: the unread body is still on the wire, and reusing it would parse
    // the body as the next request.
    private void refuse(final HttpServletRequest request, final HttpServletResponse response,
            final HttpStatus status, final ProblemType type, final String detail)
            throws IOException {
        // Before write: Jackson closes the output stream, which commits the response.
        response.setHeader("Connection", "close");
        problemWriter.write(request, response, status, type, detail);
    }
}
