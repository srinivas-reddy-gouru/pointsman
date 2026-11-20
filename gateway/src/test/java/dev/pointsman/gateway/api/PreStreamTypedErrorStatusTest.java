package dev.pointsman.gateway.api;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * R-1 (found 12-13 November 2026 on gb2, pre-existing since at least c8de5d86): a streaming request refused with a typed
 * error BEFORE the stream existed received HTTP 500. The client sent {@code Accept: text/event-stream} (as SSE clients
 * do), the advice returned its JSON envelope, Spring found no converter for a Map as text/event-stream, the handler's own
 * write failed and the container answered 500. Seen live as tokenizer_busy 503 and typed 400s turning into 500.
 *
 * <p>Driven through Spring's real dispatch (standalone MockMvc with the advice), like {@link GatewayClientErrorMappingTest}:
 * the failure being pinned is the advice's WRITE, which a direct handler call never performs. The stub's mapping has the
 * production endpoint's shape (POST, consumes JSON, an Object return).
 */
class PreStreamTypedErrorStatusTest {

    @RestController
    static class StubChat {
        @PostMapping(value = "/stub/v1/chat/completions", consumes = MediaType.APPLICATION_JSON_VALUE)
        public Object chat(@RequestParam("refuse") String refuse, @RequestBody Map<String, Object> body) {
            throw switch (refuse) {
                case "tokenizer" -> new dev.pointsman.gateway.exception.TokenizerBusyException();
                case "invalid" -> new dev.pointsman.gateway.exception.InvalidRequestException("gateway", "m-x", null);
                case "unknown" -> new dev.pointsman.gateway.exception.UpstreamOutcomeUnknownException("openai", "m-x",
                        new java.io.IOException("Connection reset"));
                case "rate" -> new dev.pointsman.gateway.ratelimit.RateLimitDeniedException("rpm", "key", 0, 10);
                default -> new IllegalStateException("unmapped");
            };
        }
    }

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(new StubChat())
                .setControllerAdvice(new GatewayExceptionHandler(null, null))
                .build();
    }

    private org.springframework.test.web.servlet.ResultActions streamRequest(String refuse) throws Exception {
        return mvc.perform(post("/stub/v1/chat/completions").param("refuse", refuse)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM)
                .content("{\"model\":\"m-x\",\"stream\":true,\"messages\":[]}"));
    }

    @Test
    @DisplayName("R-1: a typed 503 refusal of a stream (Accept text/event-stream) keeps its status and JSON envelope")
    void aTypedRefusalOfAStreamKeepsItsStatus() throws Exception {
        streamRequest("tokenizer")
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.error.code").value("tokenizer_busy"));
    }

    @Test
    @DisplayName("R-1: a typed 400 of a stream keeps its status")
    void aTyped400OfAStreamKeepsItsStatus() throws Exception {
        streamRequest("invalid")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.type").value("invalid_request_error"));
    }

    @Test
    @DisplayName("R-1 + ambiguous-send rule: upstream_outcome_unknown reaches a stream client as 502, never 500")
    void anOutcomeUnknownOfAStreamIs502() throws Exception {
        streamRequest("unknown")
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error.code").value("upstream_outcome_unknown"))
                .andExpect(jsonPath("$.error.message").value(
                        dev.pointsman.gateway.exception.UpstreamOutcomeUnknownException.MESSAGE));
    }

    @Test
    @DisplayName("R-1: the 429 rate-limit refusal of a stream keeps its status and Retry-After")
    void aRateLimitRefusalOfAStreamKeeps429() throws Exception {
        streamRequest("rate")
                .andExpect(status().isTooManyRequests())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().exists("Retry-After"));
    }

    @Test
    @DisplayName("R-1: the catch-all 502 of a stream stays 502")
    void theCatchAllOfAStreamStays502() throws Exception {
        streamRequest("other").andExpect(status().isBadGateway());
    }

    @Test
    @DisplayName("control: the same typed refusal with Accept application/json was already correct and stays so")
    void aJsonClientIsUnchanged() throws Exception {
        mvc.perform(post("/stub/v1/chat/completions").param("refuse", "tokenizer")
                        .contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"m-x\",\"messages\":[]}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("tokenizer_busy"));
    }
}
