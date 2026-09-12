package dev.pointsman.gateway.proxy;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.RequestControls;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.exception.UnsupportedRequestControlException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * G06 (September 2026 review, ruling R5), the adapter half: what each adapter forwards and what
 * it refuses by name. The OpenAI-compatible mapper honours every implemented control; the two
 * code-backed adapters refuse what their provider has no field for, never drop it.
 */
class RequestControlsAdapterTest {

    private static final ObjectMapper JSON = new ObjectMapper()
            .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private static final String BASE = "\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]";

    private static ChatCompletionRequest parse(String json) throws Exception {
        return JSON.readValue(json, ChatCompletionRequest.class);
    }

    @Test
    @DisplayName("a tool definition's strict flag reaches the OpenAI wire; the caller's schema is never rewritten")
    void strictIsForwardedVerbatim() throws Exception {
        ChatCompletionRequest req = parse("{" + BASE + ",\"tools\":[{\"type\":\"function\",\"function\":"
                + "{\"name\":\"f\",\"parameters\":{\"type\":\"object\",\"additionalProperties\":true},\"strict\":true}}]}");
        assertThat(req.tools().get(0).function().strict()).isTrue();
        var prompt = OpenAiDtoMapper.buildPrompt(req,
                dev.pointsman.gateway.registry.QuirkSet.DEFAULTS, false);
        var options = (org.springframework.ai.openai.OpenAiChatOptions) prompt.getOptions();
        var tool = (org.springframework.ai.openai.api.OpenAiApi.FunctionTool) options.getTools().get(0);
        assertThat(tool.getFunction().getStrict()).isTrue();
        assertThat(tool.getFunction().getParameters()).containsEntry("additionalProperties", true);
    }

    @Test
    @DisplayName("the OpenAI-compatible adapter forwards every implemented sampling control")
    void samplingControlsReachTheOpenAiOptions() throws Exception {
        ChatCompletionRequest req = parse("{" + BASE + ",\"stop\":[\"END\"],\"top_p\":0.9,\"seed\":42,"
                + "\"presence_penalty\":0.5,\"frequency_penalty\":-0.5,\"logit_bias\":{\"50256\":-100},"
                + "\"logprobs\":true,\"top_logprobs\":3}");
        RequestControls.validate(req);
        var options = (org.springframework.ai.openai.OpenAiChatOptions) OpenAiDtoMapper
                .buildPrompt(req, dev.pointsman.gateway.registry.QuirkSet.DEFAULTS, false).getOptions();
        assertThat(options.getStop()).containsExactly("END");
        assertThat(options.getTopP()).isEqualTo(0.9);
        assertThat(options.getSeed()).isEqualTo(42);
        assertThat(options.getPresencePenalty()).isEqualTo(0.5);
        assertThat(options.getFrequencyPenalty()).isEqualTo(-0.5);
        assertThat(options.getLogitBias()).containsEntry("50256", -100);
        assertThat(options.getLogprobs()).isTrue();
        assertThat(options.getTopLogprobs()).isEqualTo(3);
    }

    @Test
    @DisplayName("an adapter refuses by name what it cannot send, and forwards what it can")
    void codeBackedAdaptersRefuseWhatTheyCannotSend() throws Exception {
        ChatCompletionRequest seeded = parse("{" + BASE + ",\"seed\":7,\"stop\":\"END\"}");
        assertThatThrownBy(() -> RequestControls.refuseUnsupported(seeded, "anthropic",
                AnthropicProvider.UNSUPPORTED_CONTROLS))
                .isInstanceOf(UnsupportedRequestControlException.class)
                .hasMessageContaining("'seed'").hasMessageContaining("anthropic");
        assertThatCode(() -> RequestControls.refuseUnsupported(seeded, "ollama",
                OllamaProvider.UNSUPPORTED_CONTROLS)).doesNotThrowAnyException();
        ChatCompletionRequest biased = parse("{" + BASE + ",\"logit_bias\":{\"1\":1}}");
        assertThatThrownBy(() -> RequestControls.refuseUnsupported(biased, "ollama",
                OllamaProvider.UNSUPPORTED_CONTROLS))
                .hasMessageContaining("'logit_bias'");
    }
}
