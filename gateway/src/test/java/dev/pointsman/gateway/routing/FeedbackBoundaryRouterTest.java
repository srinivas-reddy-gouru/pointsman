package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.config.CatalogProperties;
import dev.pointsman.gateway.config.ModelAliasProperties;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.exception.ProviderUnavailableException;
import dev.pointsman.gateway.observability.RequestCorrelationFilter;
import dev.pointsman.gateway.quality.QualityProperties;
import dev.pointsman.gateway.quality.policy.QualityPolicyDocument;
import dev.pointsman.gateway.quality.policy.QualityPolicySnapshot;
import dev.pointsman.gateway.quality.policy.QualityPolicyVersion;
import dev.pointsman.gateway.quality.policy.QualityPolicyVersionRepository;
import dev.pointsman.gateway.quality.policy.RegistryDigests;
import dev.pointsman.gateway.quality.routing.QualityCostSelector;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.slf4j.MDC;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.random.RandomGenerator;
import java.util.random.RandomGeneratorFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * F1 (review 17 Oct 2026): a qualified model whose quality LABELS put it below the profile's {@code feedback_floor} must
 * not serve the labelling organisation through ANY path - the strategy's cost choice, its exploration, session affinity,
 * family preference or a fallback hop - through the REAL router and ladder. The declared baseline stays the explicit
 * exception, another organisation is unaffected, and the exclusion lifts as the labels age.
 *
 * <p>The group: {@code bad-model} (openai) is qualified and 100x CHEAPER, so every shortcut that ignored the exclusion
 * would visibly serve it; {@code good-model} (anthropic) is qualified and dearer; {@code base-model} (anthropic) is the
 * declared baseline. These run red on {@code abaee9c6} for the reason named in each test and green once the request's
 * boundary itself carries the exclusion.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class FeedbackBoundaryRouterTest {

    static final UUID ORG = UUID.fromString("00000000-0000-0000-0000-0000000000f1");
    static final UUID OTHER_ORG = UUID.fromString("00000000-0000-0000-0000-0000000000f2");
    static final Instant NOW = Instant.now();

    @Mock LlmProvider openai;
    @Mock LlmProvider anthropic;

    final CircuitBreakerRegistry breakers = CircuitBreakerRegistry.ofDefaults();
    final CooldownCache cooldown = new CooldownCache(Optional.empty(), 5);
    final SessionAffinity affinity = new SessionAffinity();
    final ModelRegistry registry = TestRegistries.ofPricing(new PricingProperties(Map.of(
            "bad-model", rate("0.00001"), "good-model", rate("0.001"), "base-model", rate("0.003"))));
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final RandomGenerator rng = RandomGeneratorFactory.<RandomGenerator>of("L64X128MixRandom").create(20261017L);
    final QualityCostSelector selector = new QualityCostSelector(meters, () -> rng);
    QualityPolicySnapshot snapshot = new QualityPolicySnapshot(
            Mockito.mock(QualityPolicyVersionRepository.class), QualityProperties.defaults(), null);
    long version;

    static PricingProperties.ModelRate rate(String r) {
        return new PricingProperties.ModelRate(new BigDecimal(r), new BigDecimal(r));
    }

    @BeforeEach
    void tenant() {
        MDC.put(RequestCorrelationFilter.MDC_TENANT_ID, ORG.toString());
    }

    @AfterEach
    void clear() {
        MDC.remove(RequestCorrelationFilter.MDC_TENANT_ID);
        MDC.remove(ModelRouter.PREFERRED_PROVIDER);
    }

    QualityPolicyVersion policyVersion(QualityPolicySnapshot into, double epsilon, String... qualified) {
        List<QualityPolicyDocument.Qualified> q = java.util.Arrays.stream(qualified)
                .map(m -> new QualityPolicyDocument.Qualified(m, "v1", UUID.randomUUID().toString(), "s",
                        RegistryDigests.of(registry.snapshot().entry(m)), NOW.plus(Duration.ofDays(1))))
                .toList();
        QualityPolicyDocument doc = new QualityPolicyDocument(QualityPolicyDocument.SCHEMA, NOW.plus(Duration.ofDays(2)),
                List.of(new QualityPolicyDocument.Profile("p", "support", true, new QualityPolicyDocument.Rubric("r", "1"),
                        "base-model", List.of(), List.of(), new QualityPolicyDocument.Hints("none", List.of()),
                        new QualityPolicyDocument.Pipeline("group_default", null),
                        new QualityPolicyDocument.Exploration(epsilon), q,
                        QualityPolicyDocument.Profile.SELECTION_COST, 0.8)));
        long v = ++version;
        QualityPolicyVersion pv = new QualityPolicyVersion(v,
                dev.pointsman.gateway.quality.QualityTestPolicies.canonical(doc, registry.snapshot()), "s" + v,
                doc.expiresAt(), "t", "t", null);
        into.install(pv);
        return pv;
    }

    QualityGuardedStrategy strategy(QualityPolicySnapshot snap) {
        return strategy(snap, QualityLabelCounts.NONE);
    }

    QualityGuardedStrategy strategy(QualityPolicySnapshot snap, QualityLabelCounts trusted) {
        QualityGuardedStrategy s = new QualityGuardedStrategy(snap, registry, trusted, meters, Instant::now, () -> rng);
        s.setCostSelector(selector);
        return s;
    }

    ModelRouter router(QualityGuardedStrategy quality, boolean sessionAffinity) {
        RoutingProperties.ModelGroup group = new RoutingProperties.ModelGroup("quality-guarded", List.of(
                new RoutingProperties.Candidate("openai", "bad-model", 1),
                new RoutingProperties.Candidate("anthropic", "good-model", 1),
                new RoutingProperties.Candidate("anthropic", "base-model", 1)), null, null, null, null, sessionAffinity);
        RoutingProperties props = new RoutingProperties(List.of(), "openai", Map.of("support", group));
        CandidateResolver resolver = new CandidateResolver(props, new WhenExpressionEvaluator());
        when(openai.name()).thenReturn("openai");
        when(anthropic.name()).thenReturn("anthropic");
        RouteFilterChain chain = new RouteFilterChain(List.of(new ConstraintFilter(TestRegistries.catalog(props,
                        new PricingProperties(Map.of()), new ModelAliasProperties(Map.of()), new CatalogProperties(Map.of()))),
                new HealthFilter(breakers, cooldown, ProviderCredentialPool.deploymentOnly(cooldown))), "");
        List<RoutingStrategy> strategies = List.of(new RoundRobinStrategy(), quality);
        ModelRouter router = new ModelRouter(List.of(openai, anthropic), breakers,
                RetryRegistry.of(RetryConfig.custom().maxAttempts(1).build()), resolver,
                new RoutingStrategyRegistry(strategies, "round-robin"), new DeploymentRegistry(), chain,
                new ProviderHealthRegistry(new RoutingProperties(List.of(), "openai")), cooldown,
                null, null, null, TestLadders.ladder(resolver, cooldown));
        router.setSessionAffinity(affinity);
        return router;
    }

    static ChatCompletionResponse response(String model) {
        return new ChatCompletionResponse("id", "chat.completion", 0L, model,
                List.of(new ChatChoice(0, new ChatMessage("assistant", "ok"), "stop")), new Usage(10, 5, 15));
    }

    static ChatCompletionRequest turn(int n) {
        List<ChatMessage> msgs = new java.util.ArrayList<>(List.of(new ChatMessage("user", "explain hashing")));
        for (int i = 1; i < n; i++) {
            msgs.add(new ChatMessage("assistant", "answer " + i));
            msgs.add(new ChatMessage("user", "follow-up " + i));
        }
        return new ChatCompletionRequest("support", msgs, null, null, false);
    }

    void answerWithTheRequestedModel() {
        when(openai.complete(any())).thenAnswer(inv -> response(((ChatCompletionRequest) inv.getArgument(0)).model()));
        when(anthropic.complete(any())).thenAnswer(inv -> response(((ChatCompletionRequest) inv.getArgument(0)).model()));
    }

    /** Enough confident failures that bad-model's labels put it below the 0.8 floor for ORG. */
    void labelBadModelBelowTheFloor(UUID org) {
        for (int i = 0; i < 12; i++) {
            selector.labelled(org, "p", "bad-model", false);
        }
        assertThat(selector.belowFloor(org, "p", "bad-model", 0.8)).isTrue();
    }

    @Test
    void f1_sessionAffinityCannotKeepAConversationOnAModelItsLabelsExcluded() {
        policyVersion(snapshot, 0.0, "bad-model", "good-model");
        ModelRouter router = router(strategy(snapshot), true);
        answerWithTheRequestedModel();
        // turn 1: no labels yet, bad-model is the cheapest qualified model, and the conversation is pinned to openai
        assertThat(router.complete(turn(1), Map.of(), new RoutingOutcome.Capture()).model()).isEqualTo("bad-model");
        labelBadModelBelowTheFloor(ORG);
        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();
        assertThat(router.complete(turn(2), Map.of(), capture).model())
                .as("affinity must yield: the pinned provider's only model is excluded by labels").isNotEqualTo("bad-model");
        assertThat(capture.routeConstraint().permits(dev.pointsman.gateway.routing.strategy.RouteCandidate.of("openai", "bad-model")))
                .as("the request's boundary itself excludes it").isFalse();
    }

    @Test
    void f1_familyPreferenceCannotChooseAnExcludedModel() {
        policyVersion(snapshot, 0.0, "bad-model", "good-model");
        ModelRouter router = router(strategy(snapshot), false);
        answerWithTheRequestedModel();
        labelBadModelBelowTheFloor(ORG);
        MDC.put(ModelRouter.PREFERRED_PROVIDER, "openai");
        for (int i = 0; i < 5; i++) {
            assertThat(router.complete(turn(1), Map.of(), new RoutingOutcome.Capture()).model()).isNotEqualTo("bad-model");
        }
        verify(openai, never()).complete(Mockito.argThat(r -> "bad-model".equals(r.model())));
    }

    @Test
    void f1_aFallbackHopCannotReachAnExcludedModel() {
        policyVersion(snapshot, 0.0, "bad-model", "good-model");
        ModelRouter router = router(strategy(snapshot), false);
        labelBadModelBelowTheFloor(ORG);
        // the strategy's choice (good-model or the baseline) fails on anthropic; bad-model on openai is healthy
        when(anthropic.complete(any())).thenThrow(new ProviderUnavailableException("anthropic", "good-model", null));
        when(openai.complete(any())).thenAnswer(inv -> response(((ChatCompletionRequest) inv.getArgument(0)).model()));
        for (int i = 0; i < 5; i++) {
            try {
                router.complete(turn(1), Map.of(), new RoutingOutcome.Capture());
            } catch (RuntimeException expected) {
                // every permitted destination failed: refusing is correct, crossing the boundary is not
            }
        }
        verify(openai, never()).complete(Mockito.argThat(r -> "bad-model".equals(r.model())));
    }

    @Test
    void f1_explorationNeverExploresAnExcludedModel() {
        policyVersion(snapshot, QualityPolicyDocument.MAX_EPSILON, "bad-model", "good-model");
        // the trusted counts (a different source from the feedback labels) favour bad-model, so every exploration that
        // was allowed to consider it would pick it
        QualityLabelCounts trusted = (org, profile, model) -> Optional.of("bad-model".equals(model)
                ? new QualityLabelCounts.Counts(50, 0) : new QualityLabelCounts.Counts(0, 50));
        ModelRouter router = router(strategy(snapshot, trusted), false);
        answerWithTheRequestedModel();
        labelBadModelBelowTheFloor(ORG);
        for (int i = 0; i < 200; i++) {
            assertThat(router.complete(turn(1), Map.of(), new RoutingOutcome.Capture()).model()).isNotEqualTo("bad-model");
        }
    }

    @Test
    void f1_anotherOrganisationIsUnaffectedByThisOnesLabels() {
        policyVersion(snapshot, 0.0, "bad-model", "good-model");
        ModelRouter router = router(strategy(snapshot), false);
        answerWithTheRequestedModel();
        labelBadModelBelowTheFloor(ORG);
        MDC.put(RequestCorrelationFilter.MDC_TENANT_ID, OTHER_ORG.toString());
        MDC.put(ModelRouter.PREFERRED_PROVIDER, "openai");
        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();
        assertThat(router.complete(turn(1), Map.of(), capture).model()).isEqualTo("bad-model");
        assertThat(capture.routeConstraint().permits(dev.pointsman.gateway.routing.strategy.RouteCandidate.of("openai", "bad-model")))
                .isTrue();
    }

    @Test
    void f1_theExclusionLiftsAsLabelsAgeAndTheModelIsUsableAgain() {
        policyVersion(snapshot, 0.0, "bad-model", "good-model");
        ModelRouter router = router(strategy(snapshot), false);
        answerWithTheRequestedModel();
        labelBadModelBelowTheFloor(ORG);
        MDC.put(ModelRouter.PREFERRED_PROVIDER, "openai");
        assertThat(router.complete(turn(1), Map.of(), new RoutingOutcome.Capture()).model()).isNotEqualTo("bad-model");
        // labels on ANOTHER model age bad-model's evidence below MIN_LABELS (the declared rule: ~28 labels)
        for (int i = 0; i < 40; i++) {
            selector.labelled(ORG, "p", "good-model", true);
        }
        assertThat(selector.belowFloor(ORG, "p", "bad-model", 0.8)).isFalse();
        assertThat(router.complete(turn(1), Map.of(), new RoutingOutcome.Capture()).model()).isEqualTo("bad-model");
    }

    @Test
    void f1_whenEveryQualifiedModelIsExcludedTheDeclaredBaselineServesThroughEveryPath() {
        policyVersion(snapshot, 0.0, "bad-model", "good-model");
        ModelRouter router = router(strategy(snapshot), false);
        answerWithTheRequestedModel();
        for (int r = 0; r < 30; r++) {   // interleaved, so each model's own evidence survives the other's labels
            selector.labelled(ORG, "p", "bad-model", false);
            selector.labelled(ORG, "p", "good-model", false);
        }
        MDC.put(ModelRouter.PREFERRED_PROVIDER, "openai");
        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();
        assertThat(router.complete(turn(1), Map.of(), capture).model()).isEqualTo("base-model");
        assertThat(((QualityRouteConstraint) capture.routeConstraint()).classify("base-model")).isEqualTo("baseline");
    }

    @Test
    void f1_onePolicyIdentityDecidesTheWholeRequestEvenIfThePolicyIsReplacedMidRequest() {
        // two policy versions: v1 qualifies bad-model and good-model, v2 qualifies only good-model
        QualityPolicySnapshot a = new QualityPolicySnapshot(Mockito.mock(QualityPolicyVersionRepository.class),
                QualityProperties.defaults(), null);
        QualityPolicySnapshot b = new QualityPolicySnapshot(Mockito.mock(QualityPolicyVersionRepository.class),
                QualityProperties.defaults(), null);
        policyVersion(a, 0.0, "bad-model", "good-model");
        policyVersion(b, 0.0, "good-model");
        QualityPolicySnapshot.Loaded v1 = a.current().orElseThrow();
        QualityPolicySnapshot.Loaded v2 = b.current().orElseThrow();
        QualityPolicySnapshot replacing = Mockito.mock(QualityPolicySnapshot.class);
        // the first read (the router's boundary) sees v1; every later read in the same request sees v2
        when(replacing.current()).thenReturn(Optional.of(v1)).thenReturn(Optional.of(v2));
        ModelRouter router = router(strategy(replacing), false);
        answerWithTheRequestedModel();
        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();
        router.complete(turn(1), Map.of(), capture);
        QualityRouteConstraint used = (QualityRouteConstraint) capture.routeConstraint();
        assertThat(used.policyVersion()).as("the decision carries the boundary the router judged the request by")
                .isEqualTo(v1.version());
    }
}
