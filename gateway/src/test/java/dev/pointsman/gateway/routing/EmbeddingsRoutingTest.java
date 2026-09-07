package dev.pointsman.gateway.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.EmbeddingsRequest;
import dev.pointsman.gateway.api.dto.EmbeddingsResponse;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.config.CatalogProperties;
import dev.pointsman.gateway.config.ModelAliasProperties;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.exception.AllModelsUnavailableException;
import dev.pointsman.gateway.identity.EffectiveAllowSetCalculator;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.identity.TestBundles;
import dev.pointsman.gateway.registry.CapabilityVector;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.routing.strategy.PriorityStrategy;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.routing.strategy.RoutingStrategyRegistry;
import dev.pointsman.gateway.tenancy.PricingProperties;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * The router's embed verb: the SAME ladder chat walks, and the one thing it must never do.
 *
 * <p><b>An embeddings request never falls to a different model.</b> A vector is only meaningful
 * against the model that produced it, so a fallback serving a similar model returns numbers the
 * caller stores in an index built from another geometry - nothing errors, and retrieval quality
 * decays invisibly. Two gates, the allow-set idiom: the candidate set is built from the resolved
 * model alone (structural), and the dispatch asserts the model again (the backstop for a future
 * change that reopens the first). Both are pinned here, because a filter with no assertion behind
 * it is one refactor from being a comment.
 */
class EmbeddingsRoutingTest {

    private static final String VECTORS = "text-embedding-3-small";
    /** A SECOND embeddings model. The dangerous neighbour: a chat model is already impossible
     *  (slice 1's exclusivity keeps it out of E(r) for an embeddings requirement), so the only
     *  candidate that can reach dispatch on another model is another vector model - different
     *  geometry, same shape of answer, and nothing errors. */
    private static final String OTHER_VECTORS = "text-embedding-3-large";
    private static final UUID OPENAI_KEY = UUID.randomUUID();
    private static final UUID AZURE_KEY = UUID.randomUUID();

    private DecisionLogger decisionLogger;

    @AfterEach
    void stopLogger() {
        if (decisionLogger != null) {
            decisionLogger.stop();
        }
    }

    // ── fakes: the verb is a TYPE, so the fixtures are types too ────────────────

    /** A provider that can embed. Counts its calls, and can be told to fail. */
    private static final class EmbedFake implements LlmProvider, EmbeddingProvider {
        private final String name;
        private final boolean fails;
        private final AtomicInteger calls = new AtomicInteger();

        EmbedFake(String name, boolean fails) {
            this.name = name;
            this.fails = fails;
        }

        @Override public String name() { return name; }
        @Override public boolean supports(String model) { return true; }
        @Override public ChatCompletionResponse complete(ChatCompletionRequest r) {
            throw new UnsupportedOperationException("this fixture serves vectors, not chat");
        }
        @Override public Flux<ChatChunk> stream(ChatCompletionRequest r) {
            throw new UnsupportedOperationException("this fixture serves vectors, not chat");
        }
        @Override public EmbeddingsResponse embed(EmbeddingsRequest request) {
            calls.incrementAndGet();
            if (fails) {
                throw new RuntimeException("provider " + name + " is down");
            }
            return EmbeddingsResponse.of(request.model(),
                    List.of(new float[] {0.1f, 0.2f}), new Usage(7, 0, 7));
        }
    }

    /** A provider that cannot embed at all - the typed absence slice 2 built. */
    private static final class ChatOnlyFake implements LlmProvider {
        private final String name;
        private final AtomicInteger calls = new AtomicInteger();

        ChatOnlyFake(String name) {
            this.name = name;
        }

        @Override public String name() { return name; }
        @Override public boolean supports(String model) { return true; }
        @Override public ChatCompletionResponse complete(ChatCompletionRequest r) {
            calls.incrementAndGet();
            throw new UnsupportedOperationException("never reached: this verb is not offered");
        }
        @Override public Flux<ChatChunk> stream(ChatCompletionRequest r) {
            throw new UnsupportedOperationException();
        }
    }

    // ── fixture ────────────────────────────────────────────────────────────────

    private static EmbeddingsRequest request() {
        return new EmbeddingsRequest(VECTORS, new ObjectMapper().getNodeFactory().textNode("hello"),
                null, null, null);
    }

    private static RegistrySnapshot.ProviderEntry providerEntry(String name, UUID keyId, String ref) {
        return new RegistrySnapshot.ProviderEntry(name, "openai_compatible", "https://" + name,
                Map.of(), Map.of(), 30_000, true, ref, true,
                List.of(new RegistrySnapshot.ProviderCredential(keyId, "primary", ref, true, true, null)));
    }

    /** A snapshot where the vector model lives on openai, and a SECOND provider carries a
     *  fallback model of its own - the availability tail {@code concreteRoute} builds for chat,
     *  which is precisely the cross-model hop an embeddings route must not take. */
    private static RegistrySnapshot snapshot() {
        return new RegistrySnapshot(1L,
                Map.of(VECTORS, embeddingsEntry("openai", VECTORS),
                       OTHER_VECTORS, embeddingsEntry("azure", OTHER_VECTORS)),
                Map.of(), Map.of(),
                Map.of("openai", providerEntry("openai", OPENAI_KEY, "env:HOME"),
                       "azure", providerEntry("azure", AZURE_KEY, "env:PATH")));
    }

    private static RegistrySnapshot.ModelEntry embeddingsEntry(String provider, String id) {
        return new RegistrySnapshot.ModelEntry(provider, id, new BigDecimal("0.00002"),
                BigDecimal.ZERO, 8191, null, Map.of("features", List.of("embeddings")),
                null, null, List.of());
    }

    private static PipelineContext pipelineFor(RegistrySnapshot snapshot) {
        var allowSet = new EffectiveAllowSetCalculator(true).compute(
                TestBundles.bundle(null, true, null, null, null,
                        IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                        IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, null),
                snapshot);
        return new PipelineContext(snapshot, allowSet, Requirements.embeddings(2),
                new ResolutionOutcome.Target(VECTORS, ResolutionOutcome.Reason.EXACT,
                        new ResolutionOutcome.Disclosure(VECTORS, VECTORS,
                                List.of(ResolutionOutcome.Reason.EXACT))));
    }

    private ModelRouter router(List<LlmProvider> providers, RoutingProperties props,
                               RegistrySnapshot snapshot, DecisionLogger logger) {
        CandidateResolver resolver = new CandidateResolver(props, new WhenExpressionEvaluator());
        CooldownCache cooldown = new CooldownCache(Optional.empty(), 5);
        ProviderCredentialPool pool = new ProviderCredentialPool(
                cooldown, () -> snapshot, null, new SimpleMeterRegistry());
        CircuitBreakerRegistry breakers = CircuitBreakerRegistry.ofDefaults();
        RouteFilterChain chain = new RouteFilterChain(
                List.of(new ConstraintFilter(TestRegistries.catalog(props,
                                new PricingProperties(Map.of()), new ModelAliasProperties(Map.of()),
                                new CatalogProperties(Map.of()))),
                        new HealthFilter(breakers, cooldown, pool)), "");
        ModelRouter router = new ModelRouter(providers, breakers,
                RetryRegistry.of(RetryConfig.custom().maxAttempts(1).build()), resolver,
                new RoutingStrategyRegistry(List.of(new PriorityStrategy()), "priority"),
                new DeploymentRegistry(), chain,
                new ProviderHealthRegistry(new RoutingProperties(List.of(), "openai")), cooldown,
                null, logger, null, TestLadders.ladder(resolver, cooldown));
        router.setProviderCredentialPool(pool);
        return router;
    }

    /** A group named after the model, listing it under TWO providers: two deployments, one model. */
    private static RoutingProperties twoDeployments() {
        return new RoutingProperties(List.of(), "openai", Map.of(VECTORS,
                new RoutingProperties.ModelGroup("priority", List.of(
                        new RoutingProperties.Candidate("openai", VECTORS, 1),
                        new RoutingProperties.Candidate("azure", VECTORS, 1)))));
    }

    // ── the ladder, on the same model ──────────────────────────────────────────

    @Test
    @DisplayName("the ladder falls back across two DEPLOYMENTS of the same model, and the ledger names the key that served")
    void theLadderFallsBetweenDeploymentsOfOneModel() {
        EmbedFake down = new EmbedFake("openai", true);
        EmbedFake healthy = new EmbedFake("azure", false);
        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();

        EmbeddingsResponse response = router(List.of(down, healthy), twoDeployments(), snapshot(), null)
                .embed(request(), capture, null, null, null);

        assertThat(response.data()).hasSize(1);
        assertThat(response.model()).isEqualTo(VECTORS);
        assertThat(down.calls).hasValue(1);
        assertThat(healthy.calls).as("the second DEPLOYMENT of the same model served").hasValue(1);
        assertThat(capture.servedProviderCredential())
                .as("Arc G: the outbound key that actually paid, so the ledger can attribute it")
                .isEqualTo(AZURE_KEY);
        assertThat(capture.ladder().attemptedModels())
                .as("every attempt was the resolved model - the walk is over deployments, never models")
                .containsOnly(VECTORS);
    }

    @Test
    @DisplayName("a dead deployment EXHAUSTS rather than serving a different vector model")
    void aDeadDeploymentExhaustsRatherThanFallingCrossModel() {
        // The discriminating shape, and it took a failed mutation to find it. A CHAT model can
        // never reach here: slice 1 made the embeddings claim exclusive, so E(r) excludes it for
        // an embeddings requirement and the ladder never offers it. The hazard that survives that
        // is a SECOND EMBEDDINGS MODEL - eligible, capable, and wrong - which the ladder's rung 3
        // would hand over from the group's own remaining candidates. The candidate set is built
        // from the resolved model alone, so the honest outcome is exhaustion.
        EmbedFake down = new EmbedFake("openai", true);
        EmbedFake otherModel = new EmbedFake("azure", false);
        RegistrySnapshot snapshot = snapshot();
        RoutingProperties bothVectorModels = new RoutingProperties(List.of(), "openai", Map.of(VECTORS,
                new RoutingProperties.ModelGroup("priority", List.of(
                        new RoutingProperties.Candidate("openai", VECTORS, 1),
                        new RoutingProperties.Candidate("azure", OTHER_VECTORS, 1)))));

        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();
        assertThatThrownBy(() -> router(List.of(down, otherModel), bothVectorModels, snapshot, null)
                .embed(request(), capture, pipelineFor(snapshot), null, null))
                .as("no deployment of the resolved model is left, and no other model may stand in")
                .isInstanceOf(AllModelsUnavailableException.class);

        assertThat(down.calls).hasValue(1);
        assertThat(otherModel.calls)
                .as("the other vector model was never dispatched - it would have returned numbers "
                        + "from a different geometry, and nothing downstream would have noticed")
                .hasValue(0);
        // THE DISCRIMINATOR between the two gates, and the reason it is asserted on the ladder
        // rather than on the call count: with the structural filter removed, the ladder DOES hop
        // to the other vector model and the dispatch gate refuses it - the request still exhausts
        // and the fake is still never called, so only the attempt path tells the two apart. This
        // is the mutation the ruling asks for, and it reddens here.
        assertThat(capture.ladder().attemptedModels())
                .as("the ladder never even reached for another model: the candidate set had none")
                .containsExactly(VECTORS);
    }

    @Test
    @DisplayName("the dispatch gate refuses a foreign-model candidate, naming both models")
    void theDispatchGateRefusesAForeignModel() {
        // The backstop behind the structural filter. Removing the filter in embedRoute makes the
        // ladder hand this method a foreign candidate, and this is what catches it - proven by
        // running with the filter removed, where the exhaustion pin above turns into this refusal.
        assertThatThrownBy(() -> ModelRouter.sameModel(VECTORS, RouteCandidate.of("azure", "gpt-4o-mini")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("gpt-4o-mini")
                .hasMessageContaining(VECTORS)
                .hasMessageContaining("never falls cross-model");

        // ...and it is silent for the candidate the filter is supposed to leave standing.
        ModelRouter.sameModel(VECTORS, RouteCandidate.of("azure", VECTORS));
    }

    @Test
    @DisplayName("a provider that cannot embed is eliminated BEFORE any attempt")
    void aProviderThatCannotEmbedCostsNoAttempt() {
        ChatOnlyFake cannot = new ChatOnlyFake("openai");
        EmbedFake can = new EmbedFake("azure", false);
        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();

        EmbeddingsResponse response = router(List.of(cannot, can), twoDeployments(), snapshot(), null)
                .embed(request(), capture, null, null, null);

        assertThat(response.usage()).isEqualTo(new Usage(7, 0, 7));
        assertThat(cannot.calls)
                .as("the absence is a TYPE fact, known before the call: no attempt, no counter")
                .hasValue(0);
        assertThat(can.calls).hasValue(1);
        assertThat(capture.failedAttempts())
                .as("an unoffered verb is not the arm's fault: no error penalty")
                .isEmpty();
    }

    // ── the record, and the reward that cannot fire ────────────────────────────

    @Test
    @DisplayName("an embed route writes a decision-log row with a null decision id, so no reward path can fire")
    void anEmbedRouteIsRecordedAndRewardsNothing() {
        DecisionLogRepository repository = mock(DecisionLogRepository.class);
        decisionLogger = new DecisionLogger(repository, new ObjectMapper(),
                new SimpleMeterRegistry(), 1.0, 64, 1_000);
        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();

        router(List.of(new EmbedFake("openai", false)), twoDeployments(), snapshot(), decisionLogger)
                .embed(request(), capture, null, null, null);
        decisionLogger.awaitIdle(java.time.Duration.ofSeconds(5));

        ArgumentCaptor<DecisionLogEntry> row = ArgumentCaptor.forClass(DecisionLogEntry.class);
        verify(repository).save(row.capture());
        assertThat(row.getValue().strategy()).isEqualTo("priority");
        assertThat(row.getValue().propensity())
                .as("a deterministic pick: propensity 1.0, exactly as a static chat decision logs")
                .isEqualTo(1.0);
        assertThat(row.getValue().action()).isEqualTo("openai:" + VECTORS);

        assertThat(capture.get().decisionId())
                .as("no learning strategy decided, so RoutingOutcome maps the id to null - and BOTH "
                        + "reward entries (the controller's reportReward and RewardReporter's "
                        + "reportFailure) return early on exactly that, so no reward can be reported "
                        + "for a request that has no reward signal to give")
                .isNull();
        assertThat(capture.get().strategy()).isEqualTo("priority");
    }
}
