package dev.pointsman.gateway.routing;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.config.ModelAliasProperties;
import dev.pointsman.gateway.config.ProviderProperties;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.exception.ProviderUnavailableException;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.routing.strategy.PriorityStrategy;
import dev.pointsman.gateway.routing.strategy.RoutingStrategyRegistry;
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
                CircuitBreakerRegistry.ofDefaults(), cooldown,
                ProviderCredentialPool.deploymentOnly(cooldown), 5, true, true, 5);
        router = new ModelRouter(List.of(openAi, anthropic),
                CircuitBreakerRegistry.ofDefaults(),
                RetryRegistry.of(RetryConfig.custom().maxAttempts(1).build()),
                resolver,
                new RoutingStrategyRegistry(List.of(new PriorityStrategy()), "priority"),
                new DeploymentRegistry(), new RouteFilterChain(List.of(), ""),
                new ProviderHealthRegistry(routing), cooldown, null, null, null, ladder);
        router.setRepeatPolicy(dev.pointsman.gateway.testsupport.RepeatPolicies.PERMIT_ALL);   // ladder mechanics (see RepeatPolicies)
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
                List.of(new dev.pointsman.gateway.api.dto.ChatMessage("user", "boundary test")),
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
    @DisplayName("first-chunk stall → Transient, delivery UNKNOWN → 502 upstream_outcome_unknown, NO hop (ambiguous-send rule)")
    void firstChunkStallStopsTheLadder() {
        // Changed 13 Nov 2026 (owner decision, ambiguous-send rule). This test used to assert that the stall hopped
        // to the next deployment and served: that hop sent the request a second time after a send that may have
        // reached the provider, which duplicated provider work live (transport-close runs, two stalls). It certified
        // the defect; it now pins the stop. The failed arm is still recorded for the penalty.
        when(openAi.stream(any())).thenReturn(Flux.never());   // stalls forever, no first chunk
        when(anthropic.stream(any())).thenReturn(Flux.just(CHUNK));

        StepVerifier.create(stream())
                .expectError(dev.pointsman.gateway.exception.UpstreamOutcomeUnknownException.class)
                .verify(Duration.ofSeconds(5));   // 300ms stall deadline → stop, no resend

        verify(anthropic, never()).stream(any());
        assertThat(capture.failedAttempts())
                .extracting(RoutingOutcome::armId).containsExactly("openai:m-x");
        assertThat(capture.terminalOutcomeUnknown()).isTrue();
    }

    private dev.pointsman.gateway.tenancy.UsageJournal identifiedJournal() {
        var journal = mock(dev.pointsman.gateway.tenancy.UsageJournal.class);
        when(journal.enabled()).thenReturn(true);
        router.setUsageJournal(journal);
        capture.requestIdentity(new dev.pointsman.gateway.tenancy.RequestIdentity(java.util.UUID.randomUUID(), null));
        return journal;
    }

    @Test
    @DisplayName("V52: a pre-first-byte refusal settles its send ERROR_RESPONSE; the serving send is handed to the controller")
    void aPreFirstByteRefusalSettlesItsSendAndTheServingSendIsRecorded() {
        var journal = identifiedJournal();
        when(openAi.stream(any())).thenReturn(Flux.error(
                new dev.pointsman.gateway.exception.RateLimitException("openai", "m-x", null)));
        when(anthropic.stream(any())).thenReturn(Flux.just(CHUNK));

        StepVerifier.create(stream()).expectNext(CHUNK).verifyComplete();

        var begun = org.mockito.ArgumentCaptor.forClass(dev.pointsman.gateway.tenancy.ProviderDispatch.class);
        verify(journal, org.mockito.Mockito.times(2)).beginRequestAndDispatch(any(), any(), any(), any(), begun.capture());
        assertThat(begun.getAllValues()).allMatch(dev.pointsman.gateway.tenancy.ProviderDispatch::isStreaming);
        assertThat(begun.getAllValues()).extracting(dev.pointsman.gateway.tenancy.ProviderDispatch::getSequenceNo)
                .containsExactly(1, 2);
        var settled = org.mockito.ArgumentCaptor.forClass(dev.pointsman.gateway.tenancy.ProviderDispatch.class);
        verify(journal).settleDispatch(settled.capture());
        assertThat(settled.getValue().getDispatchId()).isEqualTo(begun.getAllValues().get(0).getDispatchId());
        assertThat(settled.getValue().getOutcome())
                .isEqualTo(dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.ERROR_RESPONSE);
        assertThat(settled.getValue().getHttpStatus()).isEqualTo(429);
        assertThat(capture.servingDispatch()).as("the controller settles the send that served")
                .isNotNull()
                .extracting(dev.pointsman.gateway.tenancy.ProviderDispatch::getDispatchId)
                .isEqualTo(begun.getAllValues().get(1).getDispatchId());
        assertThat(capture.physicalAttemptId()).isEqualTo(begun.getAllValues().get(1).getDispatchId());
    }

    @Test
    @DisplayName("V52: a 502 the provider SENT is an error response; a BadGateway with no response behind it is UNKNOWN")
    void aBadGatewayIsAnErrorResponseOnlyWhenTheProviderSentOne() {
        var journal = identifiedJournal();
        var sent = org.springframework.web.reactive.function.client.WebClientResponseException.create(
                502, "Bad Gateway", null, null, null);
        when(openAi.stream(any())).thenReturn(Flux.error(
                new dev.pointsman.gateway.exception.BadGatewayException("openai", "m-x", sent)));
        when(anthropic.stream(any())).thenReturn(Flux.error(
                new dev.pointsman.gateway.exception.BadGatewayException("anthropic", "m-x",
                        new IllegalStateException("Failed to json: nope"))));

        StepVerifier.create(stream()).expectError().verify(Duration.ofSeconds(5));

        var settled = org.mockito.ArgumentCaptor.forClass(dev.pointsman.gateway.tenancy.ProviderDispatch.class);
        verify(journal, org.mockito.Mockito.times(2)).settleDispatch(settled.capture());
        assertThat(settled.getAllValues()).extracting(dev.pointsman.gateway.tenancy.ProviderDispatch::getOutcome)
                .containsExactly(dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.ERROR_RESPONSE,
                        dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.UNKNOWN);
    }

    @Test
    @DisplayName("V52: a first-chunk stall is an UNKNOWN send - it may have generated, so it is never called refused")
    void aStalledFirstChunkIsAnUnknownSend() {
        var journal = identifiedJournal();
        when(openAi.stream(any())).thenReturn(Flux.never());
        when(anthropic.stream(any())).thenReturn(Flux.just(CHUNK));

        // 13 Nov 2026: the stall now ends the request (ambiguous-send rule) instead of serving from anthropic; the
        // record of the stalled send is what this test pins, and it is unchanged.
        StepVerifier.create(stream())
                .expectError(dev.pointsman.gateway.exception.UpstreamOutcomeUnknownException.class)
                .verify(Duration.ofSeconds(5));
        verify(anthropic, never()).stream(any());

        var settled = org.mockito.ArgumentCaptor.forClass(dev.pointsman.gateway.tenancy.ProviderDispatch.class);
        verify(journal).settleDispatch(settled.capture());
        assertThat(settled.getValue().getOutcome())
                .isEqualTo(dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.UNKNOWN);
        assertThat(settled.getValue().getHttpStatus()).isNull();
    }
}
