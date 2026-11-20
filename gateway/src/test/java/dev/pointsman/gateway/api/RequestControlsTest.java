package dev.pointsman.gateway.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.exception.UnsupportedRequestControlException;
import dev.pointsman.gateway.ratelimit.TokenEstimator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * G06 (September 2026 review, ruling R5): a recognised control is implemented or refused, never
 * dropped. The budget consequence first (a caller who capped at ten with
 * {@code max_completion_tokens} had the 4096 default reserved), then the door's three classes:
 * refused by name, tolerated and deliberately undeclared, implemented and forwarded or refused
 * per adapter, and in the cache key where it changes the answer.
 */
class RequestControlsTest {

    /** Spring Boot's tolerance (FAIL_ON_UNKNOWN_PROPERTIES=false), the production semantics. */
    private static final ObjectMapper JSON = new ObjectMapper()
            .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private static ChatCompletionRequest parse(String json) throws Exception {
        return JSON.readValue(json, ChatCompletionRequest.class);
    }

    @Test
    void aRecognisedReasoningControlCannotDisappearDuringParsing() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> parse("{" + BASE + ",\"reasoning_effort\":\"high\"}"))
                .hasMessageContaining("reasoning_effort");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> parse("{" + BASE + ",\"thinking\":{\"type\":\"enabled\"}}"))
                .hasMessageContaining("thinking");
    }

    @Test
    @DisplayName("max_completion_tokens: 10 reserves an output estimate of 10, not the 4096 default")
    void maxCompletionTokensFeedsTheOutputEstimate() throws Exception {
        TokenEstimator estimator = new TokenEstimator(4096);
        ChatCompletionRequest req = parse("""
                {"model":"m","messages":[{"role":"user","content":"hi"}],"max_completion_tokens":10}""");
        assertThat(estimator.estimate(req) - estimator.promptEstimate(req))
                .as("the output half of the reservation").isEqualTo(10L);
        assertThat(req.maxTokens()).as("the alias folds into the one cap every reader uses").isEqualTo(10);
    }

    private static final String BASE = "\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]";

    @ParameterizedTest(name = "{0} is refused by name")
    @ValueSource(strings = {
            "\"response_format\":{\"type\":\"json_object\"}",
            "\"n\":3",
            "\"audio\":{\"voice\":\"alloy\",\"format\":\"wav\"}",
            "\"modalities\":[\"text\",\"audio\"]",
            "\"prediction\":{\"type\":\"content\",\"content\":\"x\"}",
            "\"web_search_options\":{}"})
    void recognisedButUnsupportedControlsAreRefusedByName(String field) throws Exception {
        String name = field.substring(1, field.indexOf('"', 1));
        ChatCompletionRequest req = parse("{" + BASE + "," + field + "}");
        assertThatThrownBy(() -> RequestControls.validate(req))
                .isInstanceOf(UnsupportedRequestControlException.class)
                .hasMessageContaining("'" + name + "'")
                .satisfies(e -> assertThat(((UnsupportedRequestControlException) e).getHttpStatus()).isEqualTo(400));
        assertThat(RequestControls.REFUSED).contains(name);
    }

    @Test
    @DisplayName("n: 1 is the one supported value and passes")
    void nOfOnePasses() throws Exception {
        assertThatCode(() -> RequestControls.validate(parse("{" + BASE + ",\"n\":1}"))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("tolerated metadata is dropped on purpose: never declared on the DTO, never refused")
    void toleratedMetadataIsUndeclaredAndPasses() throws Exception {
        java.util.Set<String> declared = new java.util.HashSet<>();
        for (var component : ChatCompletionRequest.class.getRecordComponents()) {
            // the annotation lives on the record's field (JsonProperty targets FIELD), not the component
            var jp = ChatCompletionRequest.class.getDeclaredField(component.getName())
                    .getAnnotation(com.fasterxml.jackson.annotation.JsonProperty.class);
            declared.add(jp != null ? jp.value() : component.getName());
        }
        assertThat(declared).doesNotContainAnyElementsOf(RequestControls.TOLERATED);
        assertThat(declared).containsAll(RequestControls.REFUSED);
        ChatCompletionRequest req = parse("{" + BASE + ",\"user\":\"u1\",\"metadata\":{\"k\":\"v\"},\"store\":true,"
                + "\"prompt_cache_key\":\"p\",\"safety_identifier\":\"s\",\"stream_options\":{\"include_usage\":false}}");
        assertThatCode(() -> RequestControls.validate(req)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("stop: a string or up to four strings; anything else is refused")
    void stopShapes() throws Exception {
        assertThat(parse("{" + BASE + ",\"stop\":\"END\"}").stopSequences()).containsExactly("END");
        assertThat(parse("{" + BASE + ",\"stop\":[\"a\",\"b\"]}").stopSequences()).containsExactly("a", "b");
        assertThat(parse("{" + BASE + "}").stopSequences()).isNull();
        assertThatThrownBy(() -> RequestControls.validate(parse("{" + BASE + ",\"stop\":[\"a\",\"b\",\"c\",\"d\",\"e\"]}")))
                .isInstanceOf(UnsupportedRequestControlException.class).hasMessageContaining("'stop'");
        assertThatThrownBy(() -> RequestControls.validate(parse("{" + BASE + ",\"stop\":{\"x\":1}}")))
                .isInstanceOf(UnsupportedRequestControlException.class).hasMessageContaining("'stop'");
    }

    @Test
    @DisplayName("both caps with different values is a 400; the same value is one cap")
    void twoCapsMustAgree() throws Exception {
        assertThatThrownBy(() -> RequestControls.validate(parse("{" + BASE + ",\"max_tokens\":5,\"max_completion_tokens\":10}")))
                .isInstanceOf(UnsupportedRequestControlException.class).hasMessageContaining("max_completion_tokens");
        ChatCompletionRequest same = parse("{" + BASE + ",\"max_tokens\":10,\"max_completion_tokens\":10}");
        assertThatCode(() -> RequestControls.validate(same)).doesNotThrowAnyException();
        assertThat(same.maxTokens()).isEqualTo(10);
    }

    @Test
    @DisplayName("a control that changes the answer changes the cache key; the cap does not")
    void answerAffectingControlsAreInTheCacheKey() throws Exception {
        String plain = RequestControls.cacheKey(parse("{" + BASE + ",\"max_tokens\":10}"));
        String capped = RequestControls.cacheKey(parse("{" + BASE + ",\"max_tokens\":99}"));
        String stopped = RequestControls.cacheKey(parse("{" + BASE + ",\"stop\":[\"END\"]}"));
        String seeded = RequestControls.cacheKey(parse("{" + BASE + ",\"seed\":1}"));
        assertThat(plain).isEqualTo(capped).isEmpty();
        assertThat(stopped).isNotEqualTo(plain).isNotEqualTo(seeded);
    }

    @Test
    @DisplayName("file and audio content parts are refused clearly, naming the part")
    void unproxiedContentPartsAreRefused() throws Exception {
        ChatCompletionRequest req = parse("{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":["
                + "{\"type\":\"text\",\"text\":\"summarise\"},{\"type\":\"file\",\"file\":{\"file_id\":\"f1\"}}]}]}");
        assertThatThrownBy(() -> RequestControls.validate(req))
                .isInstanceOf(UnsupportedRequestControlException.class)
                .hasMessageContaining("messages[0].content[1].type").hasMessageContaining("'file'");
    }
}
