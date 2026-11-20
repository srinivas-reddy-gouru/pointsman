package dev.pointsman.gateway.proxy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The provider's own model claim reaches {@code X-Provider-Model} on EVERY code-backed sync path, not only the
 * OpenAI mapper (campaign 61, Step 6 pilot: 200 of 200 Claude Haiku answers came back with no X-Provider-Model, so the
 * live evaluator could not verify which model served them and kept each one as unknown exposure). The controller sets
 * the header only when {@code providerModel()} is non-null; the Anthropic and Ollama mappers never set it.
 */
class ProviderModelDisclosureTest {

    private static ChatResponse response(String model) {
        ChatResponseMetadata meta = ChatResponseMetadata.builder().model(model).build();
        return new ChatResponse(List.of(new Generation(new AssistantMessage("#### 4"))), meta);
    }

    @Test
    @DisplayName("Anthropic: the provider's model claim is carried for the X-Provider-Model disclosure")
    void anthropicDisclosesTheProviderModel() {
        var r = AnthropicProvider.mapResponse(response("claude-haiku-4-5-20251001"), "claude-haiku-4-5-20251001");
        assertThat(r.providerModel()).isEqualTo("claude-haiku-4-5-20251001");
        assertThat(r.model()).as("the body keeps the request-side model, by ruling").isEqualTo("claude-haiku-4-5-20251001");
    }

    @Test
    @DisplayName("Anthropic: an alias request still discloses the concrete model the provider answered with")
    void anthropicDisclosesTheConcreteModelBehindAnAlias() {
        var r = AnthropicProvider.mapResponse(response("claude-haiku-4-5-20251001"), "claude-haiku-4-5");
        assertThat(r.providerModel()).isEqualTo("claude-haiku-4-5-20251001");
        assertThat(r.model()).isEqualTo("claude-haiku-4-5");
    }

    @Test
    @DisplayName("Ollama: the provider's model claim is carried too")
    void ollamaDisclosesTheProviderModel() {
        var r = OllamaProvider.mapResponse(response("llama3.2:3b"), "llama3.2:3b");
        assertThat(r.providerModel()).isEqualTo("llama3.2:3b");
    }

    @Test
    @DisplayName("no claim, or a blank one, stays absent: absence is never filled in with the request's name")
    void noClaimStaysAbsent() {
        assertThat(AnthropicProvider.mapResponse(response(""), "m").providerModel()).isNull();
        assertThat(OllamaProvider.mapResponse(response(" "), "m").providerModel()).isNull();
        assertThat(AnthropicProvider.mapResponse(
                new ChatResponse(List.of(new Generation(new AssistantMessage("x")))), "m").providerModel()).isNull();
    }
}
