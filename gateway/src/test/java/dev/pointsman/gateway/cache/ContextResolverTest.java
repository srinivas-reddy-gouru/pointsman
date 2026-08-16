package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.cache.content.ContentExtractor;
import dev.pointsman.gateway.cache.content.ContentPart;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The per-{@link ContextMode} embed/scope decision and the model-backed fail-open behaviour. */
class ContextResolverTest {

    private final ContentExtractor extractor = new ContentExtractor();
    private final CacheContextClient client = mock(CacheContextClient.class);
    private final ContextResolver resolver = new ContextResolver(
            extractor, new ContextCachePolicy(new MockEnvironment()), client, new SimpleMeterRegistry());

    private static ChatCompletionRequest req(ChatMessage... messages) {
        return new ChatCompletionRequest("gpt-4o-mini", List.of(messages), 256, null, false);
    }

    private static String embedded(ContextResolver.ResolvedContext ctx) {
        return ((ContentPart.TextPart) ctx.embedParts().get(0)).text();
    }

    private ChatCompletionRequest multiTurn() {
        return req(
                new ChatMessage("system", "Be concise"),
                new ChatMessage("user", "Capital of Germany?"),
                new ChatMessage("assistant", "Berlin."),
                new ChatMessage("user", "And what about France then?"));
    }

    @Test
    void lastTurnEmbedsTheLatestTurnAndDropsTheScope() {
        var ctx = resolver.resolve(multiTurn(), ContextMode.LAST_TURN);
        assertThat(embedded(ctx)).isEqualTo("user: And what about France then?");
        assertThat(ctx.scopeKey()).isEmpty();
    }

    @Test
    void exactPrefixEmbedsLatestTurnAndScopesByTheExactPriorTurns() {
        ChatCompletionRequest r = multiTurn();
        var ctx = resolver.resolve(r, ContextMode.EXACT_PREFIX);
        assertThat(embedded(ctx)).isEqualTo("user: And what about France then?");
        assertThat(ctx.scopeKey()).isEqualTo(extractor.conversationPrefix(r));
        assertThat(ctx.scopeKey()).contains("Capital of Germany?").contains("Berlin.");
    }

    @Test
    void recentWindowScopesByTheLastNTurns() {
        ChatCompletionRequest r = multiTurn();
        var ctx = resolver.resolve(r, ContextMode.RECENT_WINDOW);
        assertThat(embedded(ctx)).isEqualTo("user: And what about France then?");
        assertThat(ctx.scopeKey()).isEqualTo(extractor.recentTurns(r, 4)); // default window
    }

    @Test
    void summarizeEmbedsThePolicyServiceCondensedConversation() {
        when(client.process(any(), any())).thenReturn("Germany -> Berlin; asking about France.");
        var ctx = resolver.resolve(multiTurn(), ContextMode.SUMMARIZE);
        assertThat(embedded(ctx)).isEqualTo("Germany -> Berlin; asking about France.");
        assertThat(ctx.scopeKey()).isEmpty();
    }

    @Test
    void summarizeSkipsTheModelForASingleTurnRequest() {
        var ctx = resolver.resolve(req(new ChatMessage("user", "What is the capital of France?")),
                ContextMode.SUMMARIZE);
        assertThat(embedded(ctx)).isEqualTo("user: What is the capital of France?");
        assertThat(ctx.scopeKey()).isEmpty();
        verify(client, never()).process(any(), any()); // nothing to condense
    }

    @Test
    void modelFailureFallsOpenToExactPrefix() {
        when(client.process(any(), any())).thenThrow(new RuntimeException("policy-service down"));
        ChatCompletionRequest r = multiTurn();
        var ctx = resolver.resolve(r, ContextMode.SELECTIVE);
        // degrades to the safe, free behaviour: embed the latest turn, scope by the exact prior turns
        assertThat(embedded(ctx)).isEqualTo("user: And what about France then?");
        assertThat(ctx.scopeKey()).isEqualTo(extractor.conversationPrefix(r));
    }
}
