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

    /**
     * Step 4 contract fixture (9 Oct 2026, run contract-1): a request that OMITS the model reached
     * RegistrySnapshot.entry(null), whose immutable map throws NullPointerException on a null key, and the client got a
     * 502 "unexpected gateway exception". Tokenizer mode cannot count a request that names no model row, so it is the
     * same defined 400 as an unknown name - never a server error. The mock throws as the real snapshot does.
     */
    @Test
    void anOmittedModelIsTheDefinedRefusalNeverANullPointer() {
        var registry = mock(ModelRegistry.class);
        var snapshot = mock(RegistrySnapshot.class);
        when(registry.snapshot()).thenReturn(snapshot);
        when(snapshot.entry(null)).thenThrow(new NullPointerException("Map.of rejects a null key"));
        @SuppressWarnings("unchecked")
        var provider = (org.springframework.beans.factory.ObjectProvider<ModelRegistry>) mock(org.springframework.beans.factory.ObjectProvider.class);
        when(provider.getObject()).thenReturn(registry);
        var counter = new TokenEstimator(4096, "tokenizer", provider);
        var request = new ChatCompletionRequest(null, List.of(new ChatMessage("user", "no model named")), 10, null, false);
        assertThatThrownBy(() -> counter.promptEstimate(request))
                .isInstanceOf(dev.pointsman.gateway.exception.UnsupportedRequestControlException.class)
                .hasMessageContaining("token_encoding");
    }

    /**
     * v1 qualification gate 4 (Q04.17, 25 September 2026): admission counts BEFORE routing resolves the requested name, so
     * a request addressed to a routing group names no model row. Tokenizer mode refused every such request with a 400 -
     * the v1 profile's opt-in bandit/LinTS groups could not be called at all (measured: the learner drill's first request,
     * to a group whose two rows both declared cl100k_base). A group is counted with its candidates' declared encodings,
     * the largest count when they differ, so admission never reserves less than any candidate would count.
     */
    @Test
    void aRoutingGroupIsCountedWithItsCandidatesEncodingsAndTheLargestCountWins() {
        var registry = mock(ModelRegistry.class);
        var snapshot = mock(RegistrySnapshot.class);
        when(registry.snapshot()).thenReturn(snapshot);
        var cl100k = mock(RegistrySnapshot.ModelEntry.class);
        when(cl100k.capabilities()).thenReturn(Map.of("token_encoding", "cl100k_base"));
        var o200k = mock(RegistrySnapshot.ModelEntry.class);
        when(o200k.capabilities()).thenReturn(Map.of("token_encoding", "o200k_base"));
        when(snapshot.entry("model-a")).thenReturn(cl100k);
        when(snapshot.entry("model-b")).thenReturn(o200k);
        var counter = new TokenEstimator(4096, "tokenizer", provider(registry));
        var resolver = mock(dev.pointsman.gateway.routing.CandidateResolver.class);
        when(resolver.resolve("adaptive")).thenReturn(Optional.of(new dev.pointsman.gateway.routing.CandidateResolver.ResolvedGroup(
                "adaptive", List.of(dev.pointsman.gateway.routing.strategy.RouteCandidate.of("openai", "model-a"),
                        dev.pointsman.gateway.routing.strategy.RouteCandidate.of("openai", "model-b")), "lints", null, null)));
        counter.setCandidateResolver(provider(resolver));
        String text = "こんにちは世界、これは長めの日本語の文章です。 Mixed with some English words and code: {\"k\": [1, 2, 3]}";
        var request = new ChatCompletionRequest("adaptive", List.of(new ChatMessage("user", text)), 10, null, false);

        long group = counter.promptEstimate(request);

        long a = counter.promptEstimate(request.withModel("model-a"));
        long b = counter.promptEstimate(request.withModel("model-b"));
        assertThat(a).as("the two encodings count this text differently").isNotEqualTo(b);
        assertThat(group).isEqualTo(Math.max(a, b));
    }

    @Test
    void aGroupWithOneCandidateThatDeclaresNoEncodingIsStillRefused() {
        var registry = mock(ModelRegistry.class);
        var snapshot = mock(RegistrySnapshot.class);
        when(registry.snapshot()).thenReturn(snapshot);
        var declared = mock(RegistrySnapshot.ModelEntry.class);
        when(declared.capabilities()).thenReturn(Map.of("token_encoding", "cl100k_base"));
        var silent = mock(RegistrySnapshot.ModelEntry.class);
        when(silent.capabilities()).thenReturn(Map.of());
        when(snapshot.entry("model-a")).thenReturn(declared);
        when(snapshot.entry("model-c")).thenReturn(silent);
        var counter = new TokenEstimator(4096, "tokenizer", provider(registry));
        var resolver = mock(dev.pointsman.gateway.routing.CandidateResolver.class);
        when(resolver.resolve("mixed")).thenReturn(Optional.of(new dev.pointsman.gateway.routing.CandidateResolver.ResolvedGroup(
                "mixed", List.of(dev.pointsman.gateway.routing.strategy.RouteCandidate.of("openai", "model-a"),
                        dev.pointsman.gateway.routing.strategy.RouteCandidate.of("openai", "model-c")), "bandit", null, null)));
        counter.setCandidateResolver(provider(resolver));
        var request = new ChatCompletionRequest("mixed", List.of(new ChatMessage("user", "hello")), 10, null, false);

        assertThatThrownBy(() -> counter.promptEstimate(request)).hasMessageContaining("token_encoding");
    }

    /**
     * Batch 53 / A2: admission counts the RESOLVED route through {@link TokenEstimator.Counting}. A route with no declared
     * encoding (and a null, which never reaches the snapshot) is the defined 400; each encoding is tokenized once however
     * often admission re-resolves; and the tokenizer slot comes back on every path, a refusal inside the count included.
     */
    @Test
    void theResolvedRouteIsCountedOncePerEncodingAndEverySlotIsReturned() {
        var registry = mock(ModelRegistry.class);
        var snapshot = mock(RegistrySnapshot.class);
        when(snapshot.entry(null)).thenThrow(new NullPointerException("Map.of rejects a null key"));
        var o200k = mock(RegistrySnapshot.ModelEntry.class);
        when(o200k.capabilities()).thenReturn(Map.of("token_encoding", "o200k_base"));
        var silent = mock(RegistrySnapshot.ModelEntry.class);
        when(silent.capabilities()).thenReturn(Map.of());
        when(snapshot.entry("m-o")).thenReturn(o200k);
        when(snapshot.entry("m-silent")).thenReturn(silent);
        var counter = new TokenEstimator(4096, "tokenizer", provider(registry), 1, 0, 0);
        var request = new ChatCompletionRequest(null, List.of(new ChatMessage("user", "こんにちは世界")), 10, null, false);
        var counting = counter.counting(request);

        assertThat(counting.encodingsOf("m-o", snapshot)).containsExactly("o200k_base");
        assertThatThrownBy(() -> counting.encodingsOf("m-silent", snapshot)).hasMessageContaining("token_encoding");
        assertThatThrownBy(() -> counting.encodingsOf(null, snapshot))
                .isInstanceOf(dev.pointsman.gateway.exception.UnsupportedRequestControlException.class);
        long first = counting.count(Set.of("o200k_base"));
        assertThat(counter.counting(request.withModel("m-o")).count(Set.of("o200k_base"))).isEqualTo(first);

        // One active slot, no waiting room: a held slot would make the next count refuse tokenizer_busy.
        assertThat(counting.count(Set.of("o200k_base"))).isEqualTo(first);
        var image = request.withMessages(List.of(new ChatMessage("user", "look", List.of(
                new ContentPart("image_url", null, new ContentPart.ImageUrl("https://x/i.png", null))))));
        assertThatThrownBy(() -> counter.counting(image).count(Set.of("cl100k_base"))).hasMessageContaining("image");
        assertThat(counter.counting(request).count(Set.of("cl100k_base"))).isPositive();
    }

    @SuppressWarnings("unchecked")
    private static <T> org.springframework.beans.factory.ObjectProvider<T> provider(T bean) {
        var p = (org.springframework.beans.factory.ObjectProvider<T>) mock(org.springframework.beans.factory.ObjectProvider.class);
        when(p.getObject()).thenReturn(bean);
        when(p.getIfAvailable()).thenReturn(bean);
        return p;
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
