package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.api.dto.*;
import dev.pointsman.gateway.registry.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class TokenizerModeTest {
    @Test
    void aDeclaredEncodingCountsForeignTextAndSpecialLookingTextWithoutModelNameInference() {
        var registry = mock(ModelRegistry.class);
        var snapshot = mock(RegistrySnapshot.class);
        var row = mock(RegistrySnapshot.ModelEntry.class);
        when(registry.snapshot()).thenReturn(snapshot);
        when(snapshot.entry("gpt-4.1")).thenReturn(row);
        when(row.capabilities()).thenReturn(Map.of("token_encoding", "o200k_base"));
        @SuppressWarnings("unchecked")
        var provider = (org.springframework.beans.factory.ObjectProvider<ModelRegistry>) mock(org.springframework.beans.factory.ObjectProvider.class);
        when(provider.getObject()).thenReturn(registry);
        var counter = new TokenEstimator(4096, "tokenizer", provider);
        var request = new ChatCompletionRequest("gpt-4.1", List.of(new ChatMessage("user",
                "こんにちは世界 <|endoftext|>")), 10, null, false);
        assertThat(counter.promptEstimate(request)).isGreaterThan(6);
        assertThat(counter.account(request).kind()).isEqualTo(TokenAccount.Kind.ESTIMATE);
        assertThat(counter.account(request).method()).contains("declared-tokenizer");
        assertThatThrownBy(() -> counter.promptEstimate(request.withModel("unknown")))
                .hasMessageContaining("token_encoding");
    }

    @Test
    void foreignTextAndHistoricalToolArgumentsAreNotCountedAsOneTokenPerFourCharacters() {
        var counter = new TokenEstimator(4096);
        var request = new ChatCompletionRequest("m", List.of(new ChatMessage("user", "漢字漢字")), 10, null, false);
        assertThat(counter.promptEstimate(request)).isGreaterThan(4);
        var tool = new ChatMessage("assistant", null, List.of(), null,
                List.of(new ToolCall("call", "function", new FunctionCall("f", "x".repeat(400)))), null, null);
        assertThat(counter.promptEstimate(request.withMessages(List.of(tool)))).isGreaterThanOrEqualTo(100);
    }
}
