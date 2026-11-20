package dev.pointsman.gateway.proxy;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.exception.ProviderExceptionMapper;
import dev.pointsman.gateway.ratelimit.TokenEstimator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.anthropic.api.AnthropicCacheOptions;
import org.springframework.ai.anthropic.api.AnthropicCacheStrategy;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * v1 scope (owner ruling, campaign 66): Anthropic REQUEST-SIDE prompt-cache control is outside the forwarding contract.
 * This pins what actually happens, so the documentation states tested behaviour, not an intention: a client
 * {@code cache_control} marker, on a content block or on a message, is ACCEPTED (Boot's Jackson tolerance; no 400) and
 * silently DROPPED - the text is forwarded, the marker never reaches the Anthropic prompt, and the gateway requests no
 * Anthropic cache strategy of its own. Provider-reported cache usage is still accounted (PromptCacheUsageTest).
 */
class AnthropicCacheControlContractTest {

    private static final ObjectMapper JSON = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);   // Boot's default, as the gateway parses

    private static final String REQUEST = "{\"model\":\"claude-haiku-4-5-20251001\",\"max_tokens\":32,\"messages\":["
            + "{\"role\":\"system\",\"cache_control\":{\"type\":\"ephemeral\"},\"content\":[{\"type\":\"text\","
            + "\"text\":\"A long, reusable instruction block.\",\"cache_control\":{\"type\":\"ephemeral\"}}]},"
            + "{\"role\":\"user\",\"content\":\"hi\"}]}";

    @Test
    @DisplayName("cache_control is accepted, its text forwarded, the marker dropped: no Anthropic cache request is made")
    void cacheControlIsAcceptedAndNotForwarded() throws Exception {
        ChatCompletionRequest req = JSON.readValue(REQUEST, ChatCompletionRequest.class);   // accepted: no exception
        AnthropicChatModel model = mock(AnthropicChatModel.class);
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage("ok")))));
        TokenEstimator estimator = mock(TokenEstimator.class);
        when(estimator.defaultOutputTokens()).thenReturn(4096);
        new AnthropicProvider(model, mock(ProviderExceptionMapper.class), estimator).complete(req);

        ArgumentCaptor<Prompt> captured = ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(captured.capture());
        Prompt prompt = captured.getValue();
        assertThat(prompt.getInstructions().get(0).getText()).as("the block's text is forwarded").contains("reusable instruction");
        assertThat(String.valueOf(prompt.getInstructions())).as("no marker in the messages").doesNotContain("ephemeral", "cache_control");
        assertThat(String.valueOf(prompt.getOptions())).as("no marker in the options").doesNotContain("ephemeral");
        // the gateway requests no Anthropic cache strategy of its own
        assertThat(prompt.getOptions()).isInstanceOf(AnthropicChatOptions.class);
        AnthropicCacheOptions cache = ((AnthropicChatOptions) prompt.getOptions()).getCacheOptions();
        assertThat(cache == null || cache.getStrategy() == AnthropicCacheStrategy.NONE)
                .as("cache strategy unset or NONE: " + cache).isTrue();
    }
}
