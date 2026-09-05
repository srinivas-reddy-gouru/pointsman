package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.exception.ProviderExceptionMapper;
import dev.pointsman.gateway.ratelimit.TokenEstimator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.ollama.OllamaChatModel;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Review slice 3, the secondary: every adapter's {@code toAiMessage} switched on {@code msg.role()}
 * with no null case, so a message with no role threw NullPointerException out of the switch. The
 * role is not validated at intake, so this reached the adapters. A null role now takes the default
 * branch - the same place an unknown role has always gone - in all three mappers.
 */
class NullRoleMessageTest {

    private static ChatCompletionRequest withNullRole() {
        return new ChatCompletionRequest("m", List.of(new ChatMessage(null, "hello")), 64, null, false);
    }

    private static ChatResponse ok() {
        return new ChatResponse(List.of(new Generation(new AssistantMessage("ok"))));
    }

    @Test
    @DisplayName("the OpenAI mapper reads a null role as the default (user) branch")
    void theOpenAiMapperTreatsANullRoleAsTheDefaultBranch() {
        assertThat(OpenAiDtoMapper.toAiMessage(new ChatMessage(null, "hello")))
                .isInstanceOf(UserMessage.class);
    }

    @Test
    @DisplayName("the Anthropic adapter does not throw on a null role")
    void theAnthropicAdapterDoesNotThrowOnANullRole() {
        AnthropicChatModel model = mock(AnthropicChatModel.class);
        when(model.call(any(Prompt.class))).thenReturn(ok());
        TokenEstimator estimator = mock(TokenEstimator.class);
        when(estimator.defaultOutputTokens()).thenReturn(4096);
        AnthropicProvider provider = new AnthropicProvider(model, mock(ProviderExceptionMapper.class), estimator);

        assertThatCode(() -> provider.complete(withNullRole())).doesNotThrowAnyException();
        ArgumentCaptor<Prompt> prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(prompt.capture());
        assertThat(prompt.getValue().getInstructions().get(0)).isInstanceOf(UserMessage.class);
    }

    @Test
    @DisplayName("the Ollama adapter does not throw on a null role")
    void theOllamaAdapterDoesNotThrowOnANullRole() {
        OllamaChatModel model = mock(OllamaChatModel.class);
        when(model.call(any(Prompt.class))).thenReturn(ok());
        OllamaProvider provider = new OllamaProvider(model, mock(ProviderExceptionMapper.class));

        assertThatCode(() -> provider.complete(withNullRole())).doesNotThrowAnyException();
        ArgumentCaptor<Prompt> prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(prompt.capture());
        assertThat(prompt.getValue().getInstructions().get(0)).isInstanceOf(UserMessage.class);
    }
}
