package dev.pointsman.gateway.intake;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.ErrorEnvelope;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Bound bytes before Jackson builds a request graph, including chunked bodies. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 11)
public class RequestBodyLimitFilter extends OncePerRequestFilter {
    private final int maxBytes;
    private final ObjectMapper json;

    public RequestBodyLimitFilter(@Value("${pointsman.intake.max-body-bytes:1048576}") int maxBytes,
                                  ObjectMapper json) {
        if (maxBytes < 1 || maxBytes > 64 * 1024 * 1024)
            throw new IllegalArgumentException("pointsman.intake.max-body-bytes must be 1..67108864");
        this.maxBytes = maxBytes;
        this.json = json;
    }

    @Override protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith(request.getContextPath() + "/v1/");
    }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                               FilterChain chain) throws IOException, ServletException {
        if (request.getContentLengthLong() > maxBytes) { refuse(response); return; }
        byte[] bytes = request.getInputStream().readNBytes(maxBytes + 1);
        if (bytes.length > maxBytes) { refuse(response); return; }
        var input = new ByteArrayInputStream(bytes);
        var stream = new ServletInputStream() {
            public int read() { return input.read(); }
            public int read(byte[] b, int off, int len) { return input.read(b, off, len); }
            public boolean isFinished() { return input.available() == 0; }
            public boolean isReady() { return true; }
            public void setReadListener(ReadListener listener) {
                throw new UnsupportedOperationException("Chat requests use blocking MVC body reads");
            }
        };
        chain.doFilter(new HttpServletRequestWrapper(request) {
            @Override public ServletInputStream getInputStream() { return stream; }
            @Override public BufferedReader getReader() {
                return new BufferedReader(new InputStreamReader(stream, java.nio.charset.StandardCharsets.UTF_8));
            }
        }, response);
    }

    private void refuse(HttpServletResponse response) throws IOException {
        response.setStatus(413);
        response.setContentType("application/json");
        json.writeValue(response.getOutputStream(), ErrorEnvelope.of("Request body exceeds " + maxBytes + " bytes",
                "invalid_request_error", null, "request_too_large"));
    }
}
