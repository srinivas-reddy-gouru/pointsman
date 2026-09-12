package dev.pointsman.gateway.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.exception.UnsupportedRequestControlException;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * G06 (September 2026 review, ruling R5), fallback eligibility: a candidate whose adapter
 * cannot forward a control the request carries is removed BEFORE the ladder, so no hop lands
 * on it; when nothing eligible remains, a 400 naming the control and the adapters.
 */
class RequestControlFilterTest {

    private static final ObjectMapper JSON = new ObjectMapper()
            .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    /** A code-backed adapter that declares what it cannot send. */
    private static LlmProvider adapter(String name, Set<String> unsupported) {
        return new LlmProvider() {
            @Override public String name() { return name; }
            @Override public boolean supports(String model) { return false; }
            @Override public ChatCompletionResponse complete(ChatCompletionRequest request) { return null; }
            @Override public Flux<ChatChunk> stream(ChatCompletionRequest request) { return Flux.empty(); }
            @Override public Set<String> unsupportedRequestControls() { return unsupported; }
        };
    }

    private static final RouteCandidate OPENAI = RouteCandidate.of("openai", "gpt-4o-mini");
    private static final RouteCandidate CLAUDE = RouteCandidate.of("anthropic", "claude-haiku-4-5");
    private static final RouteCandidate LLAMA = RouteCandidate.of("ollama", "llama3");

    private final RequestControlFilter filter = new RequestControlFilter(List.of(
            adapter("anthropic", Set.of("seed", "logit_bias")),
            adapter("ollama", Set.of("logit_bias"))));

    private static RouteContext request(String extra) throws Exception {
        return new RouteContext(JSON.readValue("{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]"
                + extra + "}", ChatCompletionRequest.class), "g");
    }

    @Test
    @DisplayName("a control an adapter cannot forward removes that adapter's candidates before the ladder")
    void anIncapableAdapterIsNotEligible() throws Exception {
        assertThat(filter.apply(List.of(OPENAI, CLAUDE, LLAMA), request(",\"seed\":7")))
                .containsExactly(OPENAI, LLAMA);
        assertThat(filter.apply(List.of(OPENAI, CLAUDE, LLAMA), request(",\"logit_bias\":{\"1\":1}")))
                .containsExactly(OPENAI);
    }

    @Test
    @DisplayName("no control carried, or one every adapter forwards: the set is untouched")
    void forwardableControlsLeaveTheSetAlone() throws Exception {
        List<RouteCandidate> all = List.of(OPENAI, CLAUDE, LLAMA);
        assertThat(filter.apply(all, request(""))).isSameAs(all);
        assertThat(filter.apply(all, request(",\"stop\":\"END\",\"top_p\":0.5"))).isSameAs(all);
        assertThat(filter.apply(all, request(",\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"f\",\"strict\":false}}]")))
                .as("strict:false asks nothing of an adapter").isSameAs(all);
    }

    @Test
    @DisplayName("nothing eligible: a 400 naming the control and the adapters, not a ladder that ends in prose")
    void nothingEligibleIsARefusalByName() throws Exception {
        assertThatThrownBy(() -> filter.apply(List.of(CLAUDE, LLAMA), request(",\"logit_bias\":{\"1\":1}")))
                .isInstanceOf(UnsupportedRequestControlException.class)
                .hasMessageContaining("'logit_bias'").hasMessageContaining("anthropic, ollama")
                .satisfies(e -> assertThat(((UnsupportedRequestControlException) e).isRetryable()).isFalse());
    }
}
