package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.exception.BadGatewayException;
import dev.pointsman.gateway.exception.ProviderTimeoutException;
import dev.pointsman.gateway.exception.ProviderUnavailableException;
import dev.pointsman.gateway.exception.RateLimitException;
import dev.pointsman.gateway.exception.UpstreamOutcomeUnknownException;
import dev.pointsman.gateway.ratelimit.BudgetGate;
import dev.pointsman.gateway.routing.strategy.PriorityStrategy;
import dev.pointsman.gateway.routing.strategy.RoutingStrategyRegistry;
import dev.pointsman.gateway.tenancy.ProviderDispatch;
import dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Ambiguous-send rule (owner decision, 13 November 2026). When a send's delivery is UNKNOWN (it left, or may have, and
 * no answer attributable to the provider came back: a reset, a read or first-chunk timeout, an unreadable answer) the
 * request is not sent again: no same-provider retry and no hop to another rung. A provider's HTTP error answer is an
 * OBSERVED error (recorded ERROR_RESPONSE): since the successor of gb3 it too is surfaced, not sent again, unless the
 * RepeatPolicy permits it (production permits nothing). Synchronous requests and streams before
 * their first chunk end with 502 upstream_outcome_unknown. A send PROVEN never to have left (typed connect failure,
 * NOT_SENT) is still retried and still fails over. After a stream's first chunk the established behaviour is unchanged.
 *
 * <p>Found live on gb2 (transport-close runs 2-4, 13 Nov): failover after a received-then-reset send duplicated provider
 * work 5 of 5 times, and two first-chunk stalls did too. The two fakes stand for two providers; the call counts on
 * them are the duplicated-work measure.
 */
class AmbiguousSendRuleTest {

    private final LlmProvider openAi = mock(LlmProvider.class);
    private final LlmProvider anthropic = mock(LlmProvider.class);
    private final dev.pointsman.gateway.tenancy.UsageJournal journal = mock(dev.pointsman.gateway.tenancy.UsageJournal.class);
    private ModelRouter router;
    private RoutingOutcome.Capture capture;
    private RecordingGate gate;

    private static final ChatChunk CHUNK = new ChatChunk("id", "chat.completion.chunk", 0L, "m-x", List.of());

    @BeforeEach
    void setUp() throws Exception {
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
        // the retry registry shaped like application.yml: two attempts (the connect-only rule decides which repeat)
        RetryRegistry retries = RetryRegistry.of(RetryConfig.custom().maxAttempts(2).waitDuration(Duration.ofMillis(1))
                .retryExceptions(java.io.IOException.class, java.util.concurrent.TimeoutException.class).build());
        router = new ModelRouter(List.of(openAi, anthropic), CircuitBreakerRegistry.ofDefaults(), retries, resolver,
                new RoutingStrategyRegistry(List.of(new PriorityStrategy()), "priority"),
                new DeploymentRegistry(), new RouteFilterChain(List.of(), ""),
                new ProviderHealthRegistry(routing), cooldown, null, null, null, ladder);
        var f = ModelRouter.class.getDeclaredField("streamFirstChunkTimeoutMs");
        f.setAccessible(true);
        f.set(router, 300L);
        when(journal.enabled()).thenReturn(true);
        router.setUsageJournal(journal);
        capture = new RoutingOutcome.Capture();
        capture.requestIdentity(new dev.pointsman.gateway.tenancy.RequestIdentity(java.util.UUID.randomUUID(), null));
        gate = new RecordingGate();
    }

    private static ChatCompletionRequest request(boolean stream) {
        return new ChatCompletionRequest("grp", List.of(new ChatMessage("user", "ambiguous send")), null, null, stream);
    }

    private ChatCompletionResponse complete() {
        return router.complete(request(false), Map.of(), capture, null, null, gate);
    }

    private Flux<ChatChunk> stream() {
        return router.stream(request(true), Map.of(), capture, null, null, gate);
    }

    private static ChatCompletionResponse served(String by) {
        return new ChatCompletionResponse("id", "chat.completion", 1L, "m-x",
                List.of(new ChatChoice(0, new ChatMessage("assistant", "from " + by), "stop")), new Usage(10, 5, 15));
    }

    private List<Outcome> settledOutcomes() {
        var settled = ArgumentCaptor.forClass(ProviderDispatch.class);
        verify(journal, atLeastOnce()).settleDispatch(settled.capture());
        return settled.getAllValues().stream().map(ProviderDispatch::getOutcome).toList();
    }

    private static BadGatewayException resetAfterSend(String provider) {
        return new BadGatewayException(provider, "m-x", new java.io.IOException("Connection reset by peer"));
    }

    private static ProviderUnavailableException refused(String provider) {
        return new ProviderUnavailableException(provider, "m-x", new java.net.ConnectException("Connection refused"));
    }

    // ── synchronous ──

    @Test
    @DisplayName("sync: a reset after the send is UNKNOWN - 502 upstream_outcome_unknown, one send, no failover")
    void aSyncResetAfterTheSendStopsTheLadder() {
        when(openAi.complete(any())).thenThrow(resetAfterSend("openai"));
        when(anthropic.complete(any())).thenReturn(served("anthropic"));

        assertThatThrownBy(this::complete)
                .isInstanceOf(UpstreamOutcomeUnknownException.class)
                .satisfies(e -> {
                    var u = (UpstreamOutcomeUnknownException) e;
                    assertThat(u.getHttpStatus()).isEqualTo(502);
                    assertThat(u.getCode()).isEqualTo("upstream_outcome_unknown");
                    assertThat(u.publicMessage()).isEqualTo(UpstreamOutcomeUnknownException.MESSAGE)
                            .doesNotContain("Connection reset");
                    assertThat(u.isRetryable()).isFalse();
                });
        verify(openAi, times(1)).complete(any());
        verify(anthropic, never()).complete(any());
        assertThat(settledOutcomes()).containsExactly(Outcome.UNKNOWN);
        assertThat(gate.calls).as("the attempt's estimate is refunded (reconcile 0/0), nothing charged")
                .containsExactly("reconcile 0 0");
    }

    @Test
    @DisplayName("sync: a read timeout after the send is UNKNOWN - 502, no failover")
    void aSyncReadTimeoutStopsTheLadder() {
        when(openAi.complete(any())).thenThrow(new ProviderTimeoutException("openai", "m-x",
                new java.net.SocketTimeoutException("Read timed out")));
        when(anthropic.complete(any())).thenReturn(served("anthropic"));

        assertThatThrownBy(this::complete).isInstanceOf(UpstreamOutcomeUnknownException.class);
        verify(openAi, times(1)).complete(any());
        verify(anthropic, never()).complete(any());
        assertThat(settledOutcomes()).containsExactly(Outcome.UNKNOWN);
    }

    @Test
    @DisplayName("sync positive control: a proven NOT_SENT send is retried and then fails over and serves")
    void aSyncProvenUnsentSendStillRetriesAndFailsOver() {
        when(openAi.complete(any())).thenThrow(refused("openai"));
        when(anthropic.complete(any())).thenReturn(served("anthropic"));

        ChatCompletionResponse response = complete();

        assertThat(response.choices().get(0).message().content()).isEqualTo("from anthropic");
        verify(openAi, times(2)).complete(any());   // the same-provider retry repeats only sends that never left
        verify(anthropic, times(1)).complete(any());
        assertThat(settledOutcomes()).containsExactly(Outcome.NOT_SENT, Outcome.NOT_SENT, Outcome.OBSERVED);
    }

    @Test
    @DisplayName("sync: a refused first try whose retry is then reset stops - the retry's UNKNOWN decides")
    void aSyncRetryThatBecomesUnknownStops() {
        when(openAi.complete(any())).thenThrow(refused("openai")).thenThrow(resetAfterSend("openai"));
        when(anthropic.complete(any())).thenReturn(served("anthropic"));

        assertThatThrownBy(this::complete).isInstanceOf(UpstreamOutcomeUnknownException.class);
        verify(openAi, times(2)).complete(any());
        verify(anthropic, never()).complete(any());
        assertThat(settledOutcomes()).containsExactly(Outcome.NOT_SENT, Outcome.UNKNOWN);
    }

    @Test
    @DisplayName("sync: a provider's 429 answer is surfaced to the caller, recorded ERROR_RESPONSE, not sent again")
    void aSyncErrorAnswerIsSurfacedNotResent() {
        when(openAi.complete(any())).thenThrow(new RateLimitException("openai", "m-x", null));
        when(anthropic.complete(any())).thenReturn(served("anthropic"));

        assertThatThrownBy(this::complete).isInstanceOf(RateLimitException.class);
        verify(openAi, times(1)).complete(any());
        verify(anthropic, never()).complete(any());
        assertThat(settledOutcomes()).containsExactly(Outcome.ERROR_RESPONSE);
    }

    @Test
    @DisplayName("sync: an observed error is sent again only when the RepeatPolicy permits it (a code seam, no setting)")
    void aSyncErrorAnswerFailsOverOnlyWhenThePolicyPermits() {
        router.setRepeatPolicy((failed, next, failure) -> true);
        when(openAi.complete(any())).thenThrow(new RateLimitException("openai", "m-x", null));
        when(anthropic.complete(any())).thenReturn(served("anthropic"));

        assertThat(complete().choices().get(0).message().content()).isEqualTo("from anthropic");
        assertThat(settledOutcomes()).containsExactly(Outcome.ERROR_RESPONSE, Outcome.OBSERVED);
    }

    @Test
    @DisplayName("sync: a provider's 500 ANSWER is an observed error - recorded ERROR_RESPONSE with status 500, surfaced")
    void aSyncProviderFiveHundredAnswerIsRecordedAndSurfaced() {
        // Spring AI's response error handler raises this from the provider's HTTP 500 (no status object); it was recorded
        // UNKNOWN until the successor of gb3, and is now an observed error, distinguishable from an unknown delivery.
        when(openAi.complete(any())).thenThrow(new BadGatewayException("openai", "m-x",
                new org.springframework.ai.retry.TransientAiException("500 - {\"error\":{\"message\":\"boom\"}}")));
        when(anthropic.complete(any())).thenReturn(served("anthropic"));

        assertThatThrownBy(this::complete).isInstanceOf(BadGatewayException.class)
                .isNotInstanceOf(UpstreamOutcomeUnknownException.class);
        verify(anthropic, never()).complete(any());
        var settled = ArgumentCaptor.forClass(ProviderDispatch.class);
        verify(journal).settleDispatch(settled.capture());
        assertThat(settled.getValue().getOutcome()).isEqualTo(Outcome.ERROR_RESPONSE);
        assertThat(settled.getValue().getHttpStatus()).isEqualTo(500);
    }

    @Test
    @DisplayName("sync: an answer that could not be read and carries no provider status is UNKNOWN delivery - 502, no failover")
    void aSyncUnreadableAnswerWithoutStatusStops() {
        when(openAi.complete(any())).thenThrow(new BadGatewayException("openai", "m-x",
                new IllegalStateException("Failed to read the response body")));
        when(anthropic.complete(any())).thenReturn(served("anthropic"));

        assertThatThrownBy(this::complete).isInstanceOf(UpstreamOutcomeUnknownException.class);
        verify(anthropic, never()).complete(any());
        assertThat(settledOutcomes()).containsExactly(Outcome.UNKNOWN);
    }

    @Test
    @DisplayName("sync, production policy: every other provider rejection class is surfaced and never sent to the next provider")
    void everyProviderRejectionClassIsSurfaced() {
        java.util.List<RuntimeException> answers = java.util.List.of(
                new dev.pointsman.gateway.exception.ContextWindowExceededException("openai", "m-x", null),
                new dev.pointsman.gateway.exception.ModelNotFoundException("openai", "m-x", null),
                new dev.pointsman.gateway.exception.UpstreamAuthException("openai", "m-x", null),
                new dev.pointsman.gateway.exception.InvalidRequestException("openai", "m-x",
                        new RuntimeException("this model does not support image input")),
                new ProviderTimeoutException("openai", "m-x",
                        new org.springframework.ai.retry.TransientAiException("504 - gateway timeout")));
        for (RuntimeException answer : answers) {
            org.mockito.Mockito.reset(openAi, anthropic, journal);
            when(openAi.name()).thenReturn("openai");
            when(anthropic.name()).thenReturn("anthropic");
            when(journal.enabled()).thenReturn(true);
            org.mockito.Mockito.doThrow(answer).when(openAi).complete(any());
            when(anthropic.complete(any())).thenReturn(served("anthropic"));
            capture = new RoutingOutcome.Capture();
            capture.requestIdentity(new dev.pointsman.gateway.tenancy.RequestIdentity(java.util.UUID.randomUUID(), null));

            assertThatThrownBy(this::complete).as(answer.getClass().getSimpleName())
                    .isInstanceOf(answer.getClass()).isNotInstanceOf(UpstreamOutcomeUnknownException.class);
            verify(anthropic, never()).complete(any());
        }
    }

    // ── streaming ──

    @Test
    @DisplayName("stream: a reset before the first chunk is UNKNOWN - 502 before any event, no failover, terminal flag set")
    void aStreamResetBeforeTheFirstChunkStops() {
        when(openAi.stream(any())).thenReturn(Flux.error(resetAfterSend("openai")));
        when(anthropic.stream(any())).thenReturn(Flux.just(CHUNK));

        StepVerifier.create(stream()).expectError(UpstreamOutcomeUnknownException.class).verify(Duration.ofSeconds(5));

        verify(anthropic, never()).stream(any());
        assertThat(settledOutcomes()).containsExactly(Outcome.UNKNOWN);
        assertThat(capture.possiblyDelivered()).as("the send may have left: the exposure is recorded").isTrue();
        assertThat(capture.terminalOutcomeUnknown()).as("so settlement releases rather than charging").isTrue();
        assertThat(gate.calls).containsExactly("release");
    }

    @Test
    @DisplayName("stream: a first-chunk stall is UNKNOWN - 502, no failover")
    void aStreamFirstChunkStallStops() {
        when(openAi.stream(any())).thenReturn(Flux.never());
        when(anthropic.stream(any())).thenReturn(Flux.just(CHUNK));

        StepVerifier.create(stream()).expectError(UpstreamOutcomeUnknownException.class).verify(Duration.ofSeconds(5));

        verify(anthropic, never()).stream(any());
        assertThat(settledOutcomes()).containsExactly(Outcome.UNKNOWN);
        assertThat(capture.terminalOutcomeUnknown()).isTrue();
    }

    @Test
    @DisplayName("stream positive control: a proven NOT_SENT send fails over and the next provider serves")
    void aStreamProvenUnsentSendStillFailsOver() {
        when(openAi.stream(any())).thenReturn(Flux.error(refused("openai")));
        when(anthropic.stream(any())).thenReturn(Flux.just(CHUNK));

        StepVerifier.create(stream()).expectNext(CHUNK).verifyComplete();

        verify(anthropic, times(1)).stream(any());
        assertThat(capture.terminalOutcomeUnknown()).isFalse();
    }

    @Test
    @DisplayName("stream control: a failure after the first chunk keeps the established behaviour (its own error, no switch)")
    void aStreamFailureAfterTheFirstChunkIsUnchanged() {
        when(openAi.stream(any())).thenReturn(Flux.just(CHUNK).concatWith(Flux.error(resetAfterSend("openai"))));
        when(anthropic.stream(any())).thenReturn(Flux.just(CHUNK));

        StepVerifier.create(stream()).expectNext(CHUNK).expectError(BadGatewayException.class).verify(Duration.ofSeconds(5));

        verify(anthropic, never()).stream(any());
        assertThat(capture.terminalOutcomeUnknown()).isFalse();
    }

    @Test
    @DisplayName("stream: a 200 whose body is reset before the first chunk is an ambiguous send - 502, no failover")
    void aStreamTwoHundredResetMidBodyStops() {
        // found live (k1, attempt 4): WebClient reports a body read reset after a 200 as WebClientResponseException(200)
        var midBody = org.springframework.web.reactive.function.client.WebClientResponseException.create(
                200, "OK", null, null, null);
        midBody.initCause(new java.io.IOException("Connection reset by peer"));
        when(openAi.stream(any())).thenReturn(Flux.error(new BadGatewayException("openai", "m-x", midBody)));
        when(anthropic.stream(any())).thenReturn(Flux.just(CHUNK));

        StepVerifier.create(stream()).expectError(UpstreamOutcomeUnknownException.class).verify(Duration.ofSeconds(5));

        verify(anthropic, never()).stream(any());
        assertThat(capture.terminalOutcomeUnknown()).isTrue();
    }

    @Test
    @DisplayName("stream: a provider 500 answer in the Anthropic client's format is an observed error - surfaced, not resent")
    void aStreamProviderAnswerInTheAnthropicFormatIsSurfaced() {
        when(openAi.stream(any())).thenReturn(Flux.error(new BadGatewayException("openai", "m-x",
                new RuntimeException("Response exception, Status: [500 INTERNAL_SERVER_ERROR], Body:[boom]"))));
        when(anthropic.stream(any())).thenReturn(Flux.just(CHUNK));

        StepVerifier.create(stream()).expectErrorMatches(e -> e instanceof BadGatewayException
                && !(e instanceof UpstreamOutcomeUnknownException)).verify(Duration.ofSeconds(5));

        verify(anthropic, never()).stream(any());
        assertThat(capture.terminalOutcomeUnknown()).isFalse();
        assertThat(settledOutcomes()).containsExactly(Outcome.ERROR_RESPONSE);
    }

    @Test
    @DisplayName("stream: a provider's 503 answer before the first chunk is surfaced as 503, not resent")
    void aStreamErrorAnswerIsSurfacedNotResent() {
        when(openAi.stream(any())).thenReturn(Flux.error(new ProviderUnavailableException("openai", "m-x", null)));
        when(anthropic.stream(any())).thenReturn(Flux.just(CHUNK));

        StepVerifier.create(stream()).expectError(ProviderUnavailableException.class).verify(Duration.ofSeconds(5));

        verify(anthropic, never()).stream(any());
        assertThat(capture.terminalOutcomeUnknown()).isFalse();
    }

    @Test
    @DisplayName("stream: an observed error is sent again only when the RepeatPolicy permits it")
    void aStreamErrorAnswerFailsOverOnlyWhenThePolicyPermits() {
        router.setRepeatPolicy((failed, next, failure) -> true);
        when(openAi.stream(any())).thenReturn(Flux.error(new ProviderUnavailableException("openai", "m-x", null)));
        when(anthropic.stream(any())).thenReturn(Flux.just(CHUNK));

        StepVerifier.create(stream()).expectNext(CHUNK).verifyComplete();
        verify(anthropic, times(1)).stream(any());
    }

    /** Records what the router does with each attempt's reservation. */
    private static final class RecordingGate implements BudgetGate {
        final List<String> calls = new java.util.concurrent.CopyOnWriteArrayList<>();
        @Override public List<dev.pointsman.gateway.routing.strategy.RouteCandidate> filterAffordable(
                List<dev.pointsman.gateway.routing.strategy.RouteCandidate> c, boolean t) { return c; }
        @Override public Attempt reserve(String model) {
            return new Attempt() {
                @Override public boolean allowed() { return true; }
                @Override public void reconcile(long p, long c) { calls.add("reconcile " + p + " " + c); }
                @Override public void markServingDeferred() { calls.add("serving-deferred"); }
                @Override public void release() { calls.add("release"); }
            };
        }
        @Override public void reconcileServing(long p, long c) { }
        @Override public Optional<BigDecimal> remaining() { return Optional.empty(); }
        @Override public BigDecimal cheapestEstCost(List<String> models) { return BigDecimal.ZERO; }
    }
}
