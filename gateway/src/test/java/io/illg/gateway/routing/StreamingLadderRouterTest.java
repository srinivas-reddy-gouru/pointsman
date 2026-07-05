package io.illg.gateway.routing;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import io.illg.gateway.api.dto.ChatChunk;
import io.illg.gateway.api.dto.ChatCompletionRequest;
import io.illg.gateway.config.ModelAliasProperties;
import io.illg.gateway.config.ProviderProperties;
import io.illg.gateway.config.RoutingProperties;
import io.illg.gateway.exception.ProviderUnavailableException;
import io.illg.gateway.registry.TestRegistries;
import io.illg.gateway.routing.strategy.PriorityStrategy;
import io.illg.gateway.routing.strategy.RoutingStrategyRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * T-8 streaming boundary (REQ-S9-05), at the router seam where it is DETERMINISTIC: the ladder
 * fires pre-first-byte only; the first emitted chunk closes it forever. Mock providers make the
 * three boundary cases exact — a Flux that errors before any chunk, one that emits then dies,
 * and one that never starts (the stall). The HTTP-level in-band event shape is pinned separately
 * ({@code StreamingErrorEventTest}); the reward-side accounting in
 * {@code LadderRewardAccountingTest}.
 */
class StreamingLadderRouterTest {

    private final LlmProvider openAi = mock(LlmProvider.class);
    private final LlmProvider anthropic = mock(LlmProvider.class);

    private ModelRouter router;
    private RoutingOutcome.Capture capture;

    private static final ChatChunk CHUNK = chunk("m-x");
    private static final ChatChunk CHUNK2 = chunk("m-x");

    private static ChatChunk chunk(String model) {
        return new ChatChunk("id", "chat.completion.chunk", 0L, model, List.of());
    }

    @BeforeEach
    void setUp() {
        when(openAi.name()).thenReturn("openai");
        when(anthropic.name()).thenReturn("anthropic");
        RoutingProperties routing = new RoutingProperties(List.of(), "openai",
                Map.of("grp", new RoutingProperties.ModelGroup("priority", List.of(
                        new RoutingProperties.Candidate("openai", "m-x", 2),
                        new RoutingProperties.Candidate("anthropic", "m-x", 1)))));
        CandidateResolver resolver = new CandidateResolver(routing, new WhenExpressionEvaluator());
        CooldownCache cooldown = new CooldownCache(Optional.empty(), 5);
        FallbackLadder ladder = new FallbackLadder(resolver, new DeploymentRegistry(),
                CircuitBreakerRegistry.ofDefaults(), cooldown, 5, true, true, 5);
        router = new ModelRouter(List.of(openAi, anthropic), model -> "openai",
                CircuitBreakerRegistry.ofDefaults(),
                RetryRegistry.of(RetryConfig.custom().maxAttempts(1).build()),
                TestRegistries.ofProviders(new ProviderProperties("gpt-4o-mini", "claude-haiku-4-5", "llama3.2")),
                TestRegistries.aliasResolver(new ModelAliasProperties(Map.of())),
                resolver,
                new RoutingStrategyRegistry(List.of(new PriorityStrategy()), "priority"),
                new DeploymentRegistry(), new RouteFilterChain(List.of(), ""),
                new ProviderHealthRegistry(routing), cooldown, null, null, null, ladder);
        // A short stall deadline so the stall test is fast (the @Value default is 10s; the field
        // is package-visible via reflection-free setter? No setter — set via reflection).
        try {
            var f = ModelRouter.class.getDeclaredField("streamFirstChunkTimeoutMs");
            f.setAccessible(true);
            f.set(router, 300L);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
        capture = new RoutingOutcome.Capture();
    }

    private Flux<ChatChunk> stream() {
        return router.stream(new ChatCompletionRequest("grp",
                List.of(new io.illg.gateway.api.dto.ChatMessage("user", "boundary test")),
                null, null, true), Map.of(), capture, null, null);
    }

    @Test
    @DisplayName("pre-first-byte failure → the ladder serves from the next deployment; failed arm recorded")
    void preFirstByteFailureLadders() {
        when(openAi.stream(any())).thenReturn(Flux.error(
                new ProviderUnavailableException("openai", "m-x", null)));
        when(anthropic.stream(any())).thenReturn(Flux.just(CHUNK, CHUNK2));

        StepVerifier.create(stream())
                .expectNext(CHUNK, CHUNK2)
                .verifyComplete();

        verify(anthropic).stream(any());
        assertThat(capture.failedAttempts())
                .as("the failed primary arm was recorded for the error penalty (REQ-S9-07)")
                .extracting(RoutingOutcome::armId).containsExactly("openai:m-x");
        assertThat(capture.ladder().laddered()).isTrue();
    }

    @Test
    @DisplayName("post-first-chunk failure → NO model switch: the error propagates in-band, the other arm untouched")
    void postFirstChunkFailureNeverSwitches() {
        when(openAi.stream(any())).thenReturn(Flux.just(CHUNK)
                .concatWith(Flux.error(new ProviderUnavailableException("openai", "m-x", null))));
        when(anthropic.stream(any())).thenReturn(Flux.just(CHUNK2));

        StepVerifier.create(stream())
                .expectNext(CHUNK)                          // the boundary: one chunk crossed
                .expectError(ProviderUnavailableException.class)
                .verify(Duration.ofSeconds(5));

        verify(anthropic, never()).stream(any());           // the whole point — no switch
        assertThat(capture.failedAttempts())
                .as("a mid-serve failure is NOT a pre-first-byte attempt failure — the "
                        + "controller penalizes the SERVING arm separately (REQ-S9-05)")
                .isEmpty();
    }

    @Test
    @DisplayName("first-chunk stall → Transient → the ladder serves from the next deployment")
    void firstChunkStallLadders() {
        when(openAi.stream(any())).thenReturn(Flux.never());   // stalls forever, no first chunk
        when(anthropic.stream(any())).thenReturn(Flux.just(CHUNK));

        StepVerifier.create(stream())
                .expectNext(CHUNK)
                .expectComplete()
                .verify(Duration.ofSeconds(5));   // 300ms stall deadline → hop → serve

        verify(anthropic).stream(any());
        assertThat(capture.failedAttempts())
                .extracting(RoutingOutcome::armId).containsExactly("openai:m-x");
        assertThat(capture.ladder().lastErrorLabel()).isEqualTo("transient");
    }
}
