package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.config.CatalogProperties;
import dev.pointsman.gateway.config.ModelAliasProperties;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.exception.ProviderUnavailableException;
import dev.pointsman.gateway.exception.QualityPolicyUnavailableException;
import dev.pointsman.gateway.quality.QualityProperties;
import dev.pointsman.gateway.quality.adjudication.QualityEpochService;
import dev.pointsman.gateway.quality.policy.QualityPolicyDocument;
import dev.pointsman.gateway.quality.policy.QualityPolicySnapshot;
import dev.pointsman.gateway.quality.policy.QualityPolicyVersion;
import dev.pointsman.gateway.quality.policy.QualityPolicyVersionRepository;
import dev.pointsman.gateway.quality.policy.RegistryDigests;
import dev.pointsman.gateway.quality.routing.QualityGuardedStrategy;
import dev.pointsman.gateway.quality.routing.QualityLabelCounts;
import dev.pointsman.gateway.quality.routing.QualityRouteConstraint;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.routing.strategy.RoundRobinStrategy;
import dev.pointsman.gateway.routing.strategy.RoutingStrategy;
import dev.pointsman.gateway.routing.strategy.RoutingStrategyRegistry;
import dev.pointsman.gateway.tenancy.PricingProperties;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import reactor.core.publisher.Flux;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.random.RandomGenerator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The quality boundary through the REAL router: strategy, session affinity and the fallback ladder together
 * (AQ28, AQ29, AQ32). The group mixes a qualified model, an UNQUALIFIED model that is cheap and healthy, and the
 * declared baseline - so every shortcut that ignored the boundary would visibly serve the unqualified one.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class QualityGuardedRouterTest {

    @Mock LlmProvider openai;
    @Mock LlmProvider anthropic;

    private final CircuitBreakerRegistry breakers = CircuitBreakerRegistry.ofDefaults();
    private final CooldownCache cooldown = new CooldownCache(Optional.empty(), 5);
    private final SessionAffinity affinity = new SessionAffinity();
    private final ModelRegistry registry = TestRegistries.ofPricing(new PricingProperties(Map.of(
            "q-model", rate("0.0005"), "unq-model", rate("0.0001"), "base-model", rate("0.003"))));
    private final QualityPolicySnapshot snapshot = new QualityPolicySnapshot(
            Mockito.mock(QualityPolicyVersionRepository.class), QualityProperties.defaults(), null);
    private static final Instant NOW = Instant.now();

    private static PricingProperties.ModelRate rate(String r) {
        return new PricingProperties.ModelRate(new BigDecimal(r), new BigDecimal(r));
    }

    private void policy(long version, String... qualified) {
        List<QualityPolicyDocument.Qualified> q = java.util.Arrays.stream(qualified)
                .map(m -> new QualityPolicyDocument.Qualified(m, "v1", UUID.randomUUID().toString(), "s",
                        RegistryDigests.of(registry.snapshot().entry(m)), NOW.plus(Duration.ofDays(1))))
                .toList();
        QualityPolicyDocument doc = new QualityPolicyDocument(QualityPolicyDocument.SCHEMA, NOW.plus(Duration.ofDays(2)),
                List.of(new QualityPolicyDocument.Profile("p", "support", true, new QualityPolicyDocument.Rubric("r", "1"),
                        "base-model", List.of(), List.of(), new QualityPolicyDocument.Hints("none", List.of()),
                        new QualityPolicyDocument.Pipeline("group_default", null),
                        new QualityPolicyDocument.Exploration(0.0), q)));
        snapshot.install(new QualityPolicyVersion(version, dev.pointsman.gateway.quality.QualityTestPolicies.canonical(doc, registry.snapshot()), "s" + version,
                doc.expiresAt(), "t", "t", null));
    }

    private ModelRouter router(String strategyName, boolean sessionAffinity, List<RoutingProperties.Candidate> cands) {
        RoutingProperties.ModelGroup group = new RoutingProperties.ModelGroup(strategyName, cands, null, null, null,
                null, sessionAffinity);
        RoutingProperties props = new RoutingProperties(List.of(), "openai", Map.of("support", group));
        CandidateResolver resolver = new CandidateResolver(props, new WhenExpressionEvaluator());
        when(openai.name()).thenReturn("openai");
        when(anthropic.name()).thenReturn("anthropic");
        RouteFilterChain chain = new RouteFilterChain(List.of(new ConstraintFilter(TestRegistries.catalog(props,
                        new PricingProperties(Map.of()), new ModelAliasProperties(Map.of()), new CatalogProperties(Map.of()))),
                new HealthFilter(breakers, cooldown, ProviderCredentialPool.deploymentOnly(cooldown))), "");
        List<RoutingStrategy> strategies = List.of(new RoundRobinStrategy(),
                new QualityGuardedStrategy(snapshot, registry, QualityLabelCounts.NONE, new SimpleMeterRegistry(),
                        Instant::now, () -> RandomGenerator.of("L64X128MixRandom")));
        ModelRouter router = new ModelRouter(List.of(openai, anthropic), breakers,
                RetryRegistry.of(RetryConfig.custom().maxAttempts(1).build()), resolver,
                new RoutingStrategyRegistry(strategies, "round-robin"), new DeploymentRegistry(), chain,
                new ProviderHealthRegistry(new RoutingProperties(List.of(), "openai")), cooldown,
                null, null, null, TestLadders.ladder(resolver, cooldown));
        router.setRepeatPolicy(dev.pointsman.gateway.testsupport.RepeatPolicies.PERMIT_ALL);   // ladder mechanics (see RepeatPolicies)
        router.setSessionAffinity(affinity);
        return router;
    }

    private static ChatCompletionResponse response(String model) {
        return new ChatCompletionResponse("id", "chat.completion", 0L, model,
                List.of(new ChatChoice(0, new ChatMessage("assistant", "ok"), "stop")), new Usage(10, 5, 15));
    }

    private static ChatCompletionRequest turn(int n) {
        List<ChatMessage> msgs = new java.util.ArrayList<>(List.of(new ChatMessage("user", "explain hashing")));
        for (int i = 1; i < n; i++) {
            msgs.add(new ChatMessage("assistant", "answer " + i));
            msgs.add(new ChatMessage("user", "follow-up " + i));
        }
        return new ChatCompletionRequest("support", msgs, null, null, false);
    }

    private void answerWithTheRequestedModel() {
        when(openai.complete(any())).thenAnswer(inv -> response(((ChatCompletionRequest) inv.getArgument(0)).model()));
        when(anthropic.complete(any())).thenAnswer(inv -> response(((ChatCompletionRequest) inv.getArgument(0)).model()));
    }

    @Test
    void aq28_affinityCannotKeepAConversationOnAModelTheNewPolicyNoLongerQualifies() {
        ModelRouter router = router("quality-guarded", true, List.of(
                new RoutingProperties.Candidate("openai", "unq-model", 1),
                new RoutingProperties.Candidate("anthropic", "q-model", 1),
                new RoutingProperties.Candidate("anthropic", "base-model", 1)));
        answerWithTheRequestedModel();
        policy(1, "unq-model", "q-model");      // v1: both qualified; unq-model is cheapest
        assertThat(router.complete(turn(1), Map.of(), new RoutingOutcome.Capture()).model()).isEqualTo("unq-model");
        policy(2, "q-model");                   // v2 revokes unq-model; the conversation is pinned to openai
        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();
        assertThat(router.complete(turn(2), Map.of(), capture).model()).isEqualTo("q-model");
        assertThat(((QualityRouteConstraint) capture.routeConstraint()).classify("q-model")).isEqualTo("qualified");
    }

    @Test
    void aq29_aFailedQualifiedCallFallsToTheBaselineNeverToTheUnqualifiedSibling() {
        ModelRouter router = router("quality-guarded", false, List.of(
                new RoutingProperties.Candidate("openai", "q-model", 1),
                new RoutingProperties.Candidate("anthropic", "unq-model", 1),
                new RoutingProperties.Candidate("anthropic", "base-model", 1)));
        policy(1, "q-model");
        when(openai.complete(any())).thenThrow(new ProviderUnavailableException("openai", "q-model", null));
        when(anthropic.complete(any())).thenAnswer(inv -> response(((ChatCompletionRequest) inv.getArgument(0)).model()));
        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();
        ChatCompletionResponse served = router.complete(turn(1), Map.of(), capture);
        assertThat(served.model()).isEqualTo("base-model");
        assertThat(capture.get().armId()).isEqualTo("anthropic:base-model");   // attributed to the serving attempt
        assertThat(capture.ladder().constraintRefusals()).isPositive();          // unq-model was offered and refused
        verify(anthropic, never()).complete(Mockito.argThat(r -> "unq-model".equals(r.model())));
    }

    @Test
    void aq29_theStreamingLadderRespectsTheSameBoundary() {
        ModelRouter router = router("quality-guarded", false, List.of(
                new RoutingProperties.Candidate("openai", "q-model", 1),
                new RoutingProperties.Candidate("anthropic", "unq-model", 1),
                new RoutingProperties.Candidate("anthropic", "base-model", 1)));
        policy(1, "q-model");
        when(openai.stream(any())).thenReturn(Flux.error(new ProviderUnavailableException("openai", "q-model", null)));
        when(anthropic.stream(any())).thenAnswer(inv -> Flux.just(new ChatChunk("c", "chat.completion.chunk", 0L,
                ((ChatCompletionRequest) inv.getArgument(0)).model(), List.of())));
        ChatCompletionRequest req = new ChatCompletionRequest("support", List.of(new ChatMessage("user", "hi")),
                null, null, true);
        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();
        List<ChatChunk> chunks = router.stream(req, Map.of(), capture).collectList().block(Duration.ofSeconds(10));
        assertThat(chunks).extracting(ChatChunk::model).containsOnly("base-model");
        verify(anthropic, never()).stream(Mockito.argThat(r -> "unq-model".equals(r.model())));
    }

    @Test
    void aq32_theSameGroupOnALegacyStrategyIsUnconstrained() {
        // Discrimination check: without quality-guarded, the ladder DOES hop to the unqualified sibling. If this
        // stopped being true, the test above would no longer prove anything.
        ModelRouter router = router("round-robin", false, List.of(
                new RoutingProperties.Candidate("openai", "q-model", 1),
                new RoutingProperties.Candidate("anthropic", "unq-model", 1),
                new RoutingProperties.Candidate("anthropic", "base-model", 1)));
        when(openai.complete(any())).thenThrow(new ProviderUnavailableException("openai", "q-model", null));
        when(anthropic.complete(any())).thenAnswer(inv -> response(((ChatCompletionRequest) inv.getArgument(0)).model()));
        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();
        assertThat(router.complete(turn(1), Map.of(), capture).model()).isEqualTo("unq-model");
        assertThat(capture.routeConstraint()).isNull();
        assertThat(capture.ladder().constraint()).isNull();
    }

    @Test
    void aq26_withNoPolicyTheGroupRefusesAndNoProviderIsCalled() {
        ModelRouter router = router("quality-guarded", false, List.of(
                new RoutingProperties.Candidate("openai", "q-model", 1),
                new RoutingProperties.Candidate("anthropic", "base-model", 1)));
        assertThatThrownBy(() -> router.complete(turn(1), Map.of(), new RoutingOutcome.Capture()))
                .isInstanceOf(QualityPolicyUnavailableException.class);
        verify(openai, never()).complete(any());
        verify(anthropic, never()).complete(any());
    }
}
