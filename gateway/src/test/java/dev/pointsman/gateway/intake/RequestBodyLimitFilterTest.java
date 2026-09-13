package dev.pointsman.gateway.intake;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.assertj.core.api.Assertions.assertThat;

class RequestBodyLimitFilterTest {
    @Test
    void bothDeclaredAndChunkedOversizedBodiesAreRefusedBeforeParsing() throws Exception {
        var filter = new RequestBodyLimitFilter(8, new com.fasterxml.jackson.databind.ObjectMapper());
        for (boolean chunked : new boolean[] {false, true}) {
            var request = new MockHttpServletRequest("POST", "/v1/chat/completions") {
                @Override public long getContentLengthLong() { return chunked ? -1 : super.getContentLengthLong(); }
            };
            request.setContent("123456789".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var response = new MockHttpServletResponse();
            var parsed = new AtomicBoolean();
            filter.doFilter(request, response, (req, res) -> parsed.set(true));
            assertThat(response.getStatus()).isEqualTo(413);
            assertThat(response.getContentAsString()).contains("request_too_large");
            assertThat(parsed.get()).isFalse();
        }
    }

    @Test
    void aBodyAtTheLimitRemainsReadableByMvc() throws Exception {
        var filter = new RequestBodyLimitFilter(8, new com.fasterxml.jackson.databind.ObjectMapper());
        var request = new MockHttpServletRequest("POST", "/v1/chat/completions");
        request.setContent("12345678".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        filter.doFilter(request, new MockHttpServletResponse(), (req, res) ->
                assertThat(new String(req.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8))
                        .isEqualTo("12345678"));
    }
}
