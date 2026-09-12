package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.exception.ProviderExceptionMapper;
import dev.pointsman.gateway.exception.UnknownMessageRoleException;
import dev.pointsman.gateway.ratelimit.TokenEstimator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.ollama.OllamaChatModel;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * G07 (September 2026 review): every adapter mapped any unrecognised role to user, so a
 * {@code developer} message - instructions, in the current OpenAI contract - reached the provider
 * at the end user's priority, while the cache key and session affinity already treated developer
 * as a system-class role. Inverted from ReviewGatewayLaunchTest#developerRoleIsSentAsUser, per
 * adapter, so the three switches cannot drift apart again: role order and class at the upstream
 * boundary for system, developer, user, assistant and tool turns; an unknown role is refused by
 * the adapter rather than demoted, with the same typed 400 the door uses, so the provider
 * exception mapper never reports a caller's malformed message as the provider's failure.
 */
class MessageRoleMappingTest {

    private static final List<ChatMessage> CONVERSATION = List.of(
            new ChatMessage("system", "be brief"),
            new ChatMessage("developer", "answer in French"),
            new ChatMessage("user", "hello"),
            new ChatMessage("assistant", "bonjour"),
            new ChatMessage("user", "and now?"));

    private static ChatResponse ok() {
        return new ChatResponse(List.of(new Generation(new AssistantMessage("ok"))));
    }

    private static void assertInstructionOrder(List<Message> upstream) {
        assertThat(upstream).hasSize(5);
        assertThat(upstream.get(0)).isInstanceOf(SystemMessage.class);
        assertThat(upstream.get(1)).as("a developer turn is an instruction, not the user's text")
                .isInstanceOf(SystemMessage.class);
        assertThat(upstream.get(1).getText()).isEqualTo("answer in French");
        assertThat(upstream.get(2)).isInstanceOf(UserMessage.class);
        assertThat(upstream.get(3)).isInstanceOf(AssistantMessage.class);
        assertThat(upstream.get(4)).isInstanceOf(UserMessage.class);
    }

    @Test
    @DisplayName("the OpenAI mapper sends a developer turn as an instruction, and refuses an unknown role")
    void theOpenAiMapperMapsDeveloperToTheInstructionClass() {
        List<Message> upstream = CONVERSATION.stream().map(OpenAiDtoMapper::toAiMessage).toList();
        assertInstructionOrder(upstream);
        assertThat(OpenAiDtoMapper.toAiMessage(new ChatMessage("tool", "42", List.of(), null, null, "call-1", "lookup")))
                .isInstanceOf(org.springframework.ai.chat.messages.ToolResponseMessage.class);
        assertThatThrownBy(() -> OpenAiDtoMapper.toAiMessage(new ChatMessage("narrator", "once upon a time")))
                .as("an unknown role is never silently a user turn")
                .isInstanceOf(UnknownMessageRoleException.class).hasMessageContaining("narrator");
    }

    @Test
    @DisplayName("the Anthropic adapter sends a developer turn as an instruction, and refuses an unknown role")
    void theAnthropicAdapterMapsDeveloperToTheInstructionClass() {
        AnthropicChatModel model = mock(AnthropicChatModel.class);
        when(model.call(any(Prompt.class))).thenReturn(ok());
        TokenEstimator estimator = mock(TokenEstimator.class);
        when(estimator.defaultOutputTokens()).thenReturn(4096);
        AnthropicProvider provider = new AnthropicProvider(model, mock(ProviderExceptionMapper.class), estimator);
        provider.complete(new ChatCompletionRequest("m", CONVERSATION, 64, null, false));
        ArgumentCaptor<Prompt> prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(prompt.capture());
        assertInstructionOrder(prompt.getValue().getInstructions());
        assertThatThrownBy(() -> provider.complete(new ChatCompletionRequest("m",
                List.of(new ChatMessage("narrator", "once upon a time")), 64, null, false)))
                .isInstanceOf(UnknownMessageRoleException.class).hasMessageContaining("narrator");
    }

    @Test
    @DisplayName("the Ollama adapter sends a developer turn as an instruction, and refuses an unknown role")
    void theOllamaAdapterMapsDeveloperToTheInstructionClass() {
        OllamaChatModel model = mock(OllamaChatModel.class);
        when(model.call(any(Prompt.class))).thenReturn(ok());
        OllamaProvider provider = new OllamaProvider(model, mock(ProviderExceptionMapper.class));
        provider.complete(new ChatCompletionRequest("m", CONVERSATION, 64, null, false));
        ArgumentCaptor<Prompt> prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(prompt.capture());
        assertInstructionOrder(prompt.getValue().getInstructions());
        assertThatThrownBy(() -> provider.complete(new ChatCompletionRequest("m",
                List.of(new ChatMessage("narrator", "once upon a time")), 64, null, false)))
                .isInstanceOf(UnknownMessageRoleException.class).hasMessageContaining("narrator");
    }
}
