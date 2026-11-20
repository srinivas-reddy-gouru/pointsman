package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.exception.GatewayException;
import dev.pointsman.gateway.exception.ProviderExceptionMapper;
import dev.pointsman.gateway.ratelimit.TokenEstimator;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.LlmProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class NativeProviderTimeoutBindingTest {
    private final ChatCompletionRequest request = new ChatCompletionRequest("test",
            List.of(new ChatMessage("user", "test")), 16, null, false);

    private LlmProvider provider(String name, Supplier<Duration> timeout, boolean streaming) {
        var mapper = new ProviderExceptionMapper(List.of());
        if (name.equals("anthropic")) {
            var model = mock(AnthropicChatModel.class);
            if (streaming) when(model.stream(any(Prompt.class))).thenAnswer(call -> {
                assertThat(ProviderReadTimeout.current()).isNull();
                return Flux.empty();
            });
            else when(model.call(any(Prompt.class))).thenAnswer(call -> {
                assertThat(ProviderReadTimeout.current()).isEqualTo(Duration.ofMillis(1234));
                throw new IllegalStateException("test provider failure");
            });
            return new AnthropicProvider(model, mapper, new TokenEstimator(64), timeout);
        }
        var model = mock(OllamaChatModel.class);
        if (streaming) when(model.stream(any(Prompt.class))).thenAnswer(call -> {
            assertThat(ProviderReadTimeout.current()).isNull();
            return Flux.empty();
        });
        else when(model.call(any(Prompt.class))).thenAnswer(call -> {
            assertThat(ProviderReadTimeout.current()).isEqualTo(Duration.ofMillis(1234));
            throw new IllegalStateException("test provider failure");
        });
        return new OllamaProvider(model, mapper, timeout);
    }

    @ParameterizedTest @ValueSource(strings = {"anthropic", "ollama"})
    void failureClearsTheBinding(String name) {
        var adapter = provider(name, () -> Duration.ofMillis(1234), false);
        assertThatThrownBy(() -> adapter.complete(request)).isInstanceOf(GatewayException.class);
        assertThat(ProviderReadTimeout.current()).isNull();
    }

    @ParameterizedTest @ValueSource(strings = {"anthropic", "ollama"})
    void nestedFailureRestoresThePriorBinding(String name) {
        var adapter = provider(name, () -> Duration.ofMillis(1234), false);
        ProviderReadTimeout.withSync(Duration.ofSeconds(9), () -> {
            assertThatThrownBy(() -> adapter.complete(request)).isInstanceOf(GatewayException.class);
            assertThat(ProviderReadTimeout.current()).isEqualTo(Duration.ofSeconds(9));
            return null;
        });
        assertThat(ProviderReadTimeout.current()).isNull();
    }

    @ParameterizedTest @ValueSource(strings = {"anthropic", "ollama"})
    void streamingNeverUsesTheSynchronousTimeout(String name) {
        var adapter = provider(name, () -> { throw new AssertionError("sync resolver called for stream"); }, true);
        assertThat(adapter.stream(request).collectList().block(Duration.ofSeconds(2))).isEmpty();
        assertThat(ProviderReadTimeout.current()).isNull();
    }

    @Test void resolvesTheCorrectRowFromEachFreshSnapshot() {
        var registry = mock(ModelRegistry.class);
        var first = mock(RegistrySnapshot.class);
        var second = mock(RegistrySnapshot.class);
        when(first.providers()).thenReturn(Map.of("anthropic", row("anthropic", 1700), "ollama", row("ollama", 2700)));
        when(second.providers()).thenReturn(Map.of("anthropic", row("anthropic", null)));
        when(registry.snapshot()).thenReturn(first, first, second);
        assertThat(ProviderReadTimeout.forProvider(registry, "anthropic", 60000)).isEqualTo(Duration.ofMillis(1700));
        assertThat(ProviderReadTimeout.forProvider(registry, "ollama", 60000)).isEqualTo(Duration.ofMillis(2700));
        assertThat(ProviderReadTimeout.forProvider(registry, "anthropic", 60000)).isEqualTo(Duration.ofSeconds(60));
        verify(registry, times(3)).snapshot();
    }

    @Test void absentRegistryUsesDefaultAndInvalidTimeoutIsRefused() {
        assertThat(ProviderReadTimeout.forProvider(null, "ollama", 2300)).isEqualTo(Duration.ofMillis(2300));
        assertThatThrownBy(() -> ProviderReadTimeout.forProvider(null, "ollama", 0)).isInstanceOf(IllegalArgumentException.class);
        var registry = mock(ModelRegistry.class);
        var snapshot = mock(RegistrySnapshot.class);
        when(registry.snapshot()).thenReturn(snapshot);
        when(snapshot.providers()).thenReturn(Map.of("ollama", row("ollama", -1)));
        assertThatThrownBy(() -> ProviderReadTimeout.forProvider(registry, "ollama", 60000)).isInstanceOf(IllegalArgumentException.class);
    }

    private RegistrySnapshot.ProviderEntry row(String provider, Integer timeout) {
        return new RegistrySnapshot.ProviderEntry(provider, provider, null, Map.of(), Map.of(), timeout, true, "env:SHELL", true);
    }
}
