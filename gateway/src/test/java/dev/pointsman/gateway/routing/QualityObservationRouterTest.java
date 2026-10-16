package dev.pointsman.gateway.routing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.config.CatalogProperties;
import dev.pointsman.gateway.config.ModelAliasProperties;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.quality.QualityProperties;
import dev.pointsman.gateway.quality.adjudication.QualityEpochService;
import dev.pointsman.gateway.quality.auxiliary.AuxAllowance;
import dev.pointsman.gateway.quality.auxiliary.QualityAuxAttempt;
import dev.pointsman.gateway.quality.auxiliary.QualityAuxLedger;
import dev.pointsman.gateway.quality.observation.AlternativeAnswerCollector;
import dev.pointsman.gateway.quality.observation.QualityDecisionObserver;
import dev.pointsman.gateway.quality.policy.QualityPolicyDocument;
import dev.pointsman.gateway.quality.policy.QualityPolicySnapshot;
import dev.pointsman.gateway.quality.policy.QualityPolicyVersion;
import dev.pointsman.gateway.quality.policy.QualityPolicyVersionRepository;
import dev.pointsman.gateway.quality.policy.RegistryDigests;
import dev.pointsman.gateway.quality.routing.QualityGuardedStrategy;
import dev.pointsman.gateway.quality.routing.QualityLabelCounts;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.routing.strategy.PriorityStrategy;
import dev.pointsman.gateway.routing.strategy.RoutingStrategy;
import dev.pointsman.gateway.routing.strategy.RoutingStrategyRegistry;
import dev.pointsman.gateway.tenancy.PricingProperties;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.random.RandomGenerator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * Decision-only observation and alternative answers (S6; AQ46, AQ47) and the quality decision record (AQ48), through
 * the REAL router and the REAL decision logger.
 */
class QualityObservationRouterTest {

    final LlmProvider openai = Mockito.mock(LlmProvider.class);
    final CircuitBreakerRegistry breakers = CircuitBreakerRegistry.ofDefaults();
    final CooldownCache cooldown = new CooldownCache(Optional.empty(), 5);
    final ModelRegistry registry = TestRegistries.ofPricing(new PricingProperties(Map.of(
            "base-model", rate("0.003"), "q-model", rate("0.0005"))));
    final QualityPolicySnapshot snapshot = new QualityPolicySnapshot(
            Mockito.mock(QualityPolicyVersionRepository.class), QualityProperties.defaults(), null);
    final QualityGuardedStrategy quality = new QualityGuardedStrategy(snapshot, registry, QualityLabelCounts.NONE,
            new SimpleMeterRegistry(), Instant::now, () -> RandomGenerator.of("L64X128MixRandom"));
    final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    @AfterEach
    void stop() {
        executor.shutdownNow();
    }

    static PricingProperties.ModelRate rate(String r) {
        return new PricingProperties.ModelRate(new BigDecimal(r), new BigDecimal(r));
    }

    void policy(String group, double epsilon) {
        QualityPolicyDocument doc = new QualityPolicyDocument(QualityPolicyDocument.SCHEMA, Instant.now().plus(Duration.ofDays(2)),
                List.of(new QualityPolicyDocument.Profile("p", group, true, new QualityPolicyDocument.Rubric("r", "1"),
                        "base-model", List.of(), List.of(), new QualityPolicyDocument.Hints("none", List.of()),
                        new QualityPolicyDocument.Pipeline("group_default", null), new QualityPolicyDocument.Exploration(epsilon),
                        List.of(new QualityPolicyDocument.Qualified("q-model", "v1", UUID.randomUUID().toString(), "s",
                                RegistryDigests.of(registry.snapshot().entry("q-model")), Instant.now().plus(Duration.ofDays(1)))))));
        snapshot.install(new QualityPolicyVersion(1, dev.pointsman.gateway.quality.QualityTestPolicies.canonical(doc, registry.snapshot()), "s", doc.expiresAt(), "t", "t", null));
    }

    ModelRouter router(String strategy, DecisionLogger logger, DecisionObserver... observers) {
        RoutingProperties.ModelGroup group = new RoutingProperties.ModelGroup(strategy, List.of(
                new RoutingProperties.Candidate("openai", "base-model", 1),
                new RoutingProperties.Candidate("openai", "q-model", 1)));
        RoutingProperties props = new RoutingProperties(List.of(), "openai", Map.of("plain", group));
        CandidateResolver resolver = new CandidateResolver(props, new WhenExpressionEvaluator());
        when(openai.name()).thenReturn("openai");
        Mockito.doAnswer(inv -> new ChatCompletionResponse("id", "chat.completion", 0L,
                ((ChatCompletionRequest) inv.getArgument(0)).model(),
                List.of(new ChatChoice(0, new ChatMessage("assistant", "ok"), "stop")), new Usage(10, 5, 15)))
                .when(openai).complete(any());
        RouteFilterChain chain = new RouteFilterChain(List.of(new ConstraintFilter(TestRegistries.catalog(props,
                        new PricingProperties(Map.of()), new ModelAliasProperties(Map.of()), new CatalogProperties(Map.of()))),
                new HealthFilter(breakers, cooldown, ProviderCredentialPool.deploymentOnly(cooldown))), "");
        List<RoutingStrategy> strategies = List.of(new PriorityStrategy(), quality);
        ModelRouter r = new ModelRouter(List.of(openai), breakers, RetryRegistry.of(RetryConfig.custom().maxAttempts(1).build()),
                resolver, new RoutingStrategyRegistry(strategies, "priority"), new DeploymentRegistry(), chain,
                new ProviderHealthRegistry(new RoutingProperties(List.of(), "openai")), cooldown, null, logger, null,
                TestLadders.ladder(resolver, cooldown));
        r.setDecisionObservers(List.of(observers));
        return r;
    }

    @Test
    void aGroupRequestIsNotDirectAndCarriesNoObservationScopeEvenWithLearnFromDirectOn() {
        ModelRouter on = router("priority", null);
        on.setDirectLearning(ModelRouterTest.observingDirectLearning());
        RoutingOutcome.Capture c = new RoutingOutcome.Capture();
        on.complete(req(1), Map.of(), c);
        assertThat(c.routeConstraint()).isNull();
    }

    static ChatCompletionRequest req(int i) {
        return new ChatCompletionRequest("plain", List.of(new ChatMessage("user", "q" + i)), null, null, false);
    }

    @Test
    void aq46_observationChangesNothingServedAndStaysBounded() {
        policy("plain", 0.0);
        QualityDecisionObserver observer = new QualityDecisionObserver(snapshot, quality, new SimpleMeterRegistry(), null);
        ModelRouter observed = router("priority", null, observer);
        ModelRouter control = router("priority", null);
        for (int i = 0; i < 300; i++) {
            RoutingOutcome.Capture a = new RoutingOutcome.Capture();
            RoutingOutcome.Capture b = new RoutingOutcome.Capture();
            assertThat(observed.complete(req(i), Map.of(), a).model()).isEqualTo(control.complete(req(i), Map.of(), b).model());
            assertThat(a.get().armId()).isEqualTo(b.get().armId());
            assertThat(a.routeConstraint()).isNull();               // nothing enforced, nothing attached
        }
        var recent = observer.recent();
        assertThat(recent).hasSize(256);                            // the buffer is bounded
        assertThat(recent.get(0).served()).isEqualTo("base-model"); // priority served the baseline...
        assertThat(recent.get(0).wouldServe()).isEqualTo("q-model"); // ...quality-guarded would have served q-model
        assertThat(recent.get(0).wouldState()).isEqualTo("qualified");
    }

    /** A recording allowance for the alternative-answer path. */
    static final class Recorder implements AuxAllowance {
        final List<String> log = Collections.synchronizedList(new ArrayList<>());

        @Override
        public QualityAuxLedger.Result reserve(QualityAuxAttempt.Kind kind, String correlation, Long bound) {
            if (bound == null) {
                log.add("refused unbounded " + kind);
                return new QualityAuxLedger.Refused("unbounded");
            }
            log.add("reserve " + kind);
            return new QualityAuxLedger.Admitted(UUID.randomUUID(), bound);
        }

        @Override
        public boolean settle(UUID id, Long actual, boolean possiblySent, String note) {
            log.add("settle " + actual);
            return true;
        }
    }

    static QualityProperties props(boolean alternatives, boolean consent, double rate, int perMinute) {
        Map<String, Object> m = new java.util.HashMap<>();
        m.put("pointsman.quality.observation.decision-only", "true");
        m.put("pointsman.quality.observation.alternative-answers", String.valueOf(alternatives));
        m.put("pointsman.quality.observation.alternative-rate", String.valueOf(rate));
        m.put("pointsman.quality.observation.max-alternatives-per-minute", String.valueOf(perMinute));
        m.put("pointsman.quality.judge.payload-consent", String.valueOf(consent));
        m.put("pointsman.quality.aux.enabled", "true");
        m.put("pointsman.quality.aux.account-id", "ops");
        m.put("pointsman.quality.aux.max-calls", "100");
        m.put("pointsman.quality.aux.max-spend-micros", "100000");
        m.put("pointsman.quality.aux.max-concurrent", "4");
        m.put("pointsman.quality.aux.max-attempt-micros", "1000");
        return new Binder(new MapConfigurationPropertySource(m)).bindOrCreate("pointsman.quality", QualityProperties.class);
    }

    @Test
    void aq47_alternativeAnswersAreAPaidSeparatelyPermittedBoundedSideChannelWhoseContentIsDropped() throws Exception {
        policy("plain", 0.0);
        List<String> altModels = new CopyOnWriteArrayList<>();
        LlmProvider alt = Mockito.mock(LlmProvider.class);
        when(alt.name()).thenReturn("openai");          // the governed seam keys its breaker by provider name (C4)
        when(alt.complete(any())).thenAnswer(inv -> {
            altModels.add(((ChatCompletionRequest) inv.getArgument(0)).model());
            return new ChatCompletionResponse("a", "chat.completion", 0L, "q-model",
                    List.of(new ChatChoice(0, new ChatMessage("assistant", "SECRET ALTERNATIVE ANSWER"), "stop")), new Usage(5, 5, 10));
        });
        Recorder ledger = new Recorder();
        // Without consent nothing happens at all.
        AlternativeAnswerCollector noConsent = new AlternativeAnswerCollector(props(true, false, 0.1, 10), ledger,
                n -> Optional.of(alt), executor, new SimpleMeterRegistry(),
                () -> RandomGenerator.of("L64X128MixRandom"), Instant::now);
        assertThat(noConsent.permitted()).isFalse();
        // With every permission: rate 0.1 and a cap of 5 per minute.
        AlternativeAnswerCollector collector = new AlternativeAnswerCollector(props(true, true, 0.1, 5), ledger,
                n -> Optional.of(alt), executor, new SimpleMeterRegistry(),
                () -> RandomGenerator.of("L64X128MixRandom"), () -> Instant.parse("2026-10-01T12:00:00Z"));
        collector.setRegistry(registry::snapshot);
        collector.setDispatch(dev.pointsman.gateway.quality.auxiliary.AuxDispatch.of(new dev.pointsman.gateway.routing.SingleAttemptDispatch(dev.pointsman.gateway.routing.ProviderCredentialPool.deploymentOnly(), io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry.ofDefaults(), null)));   // the real governed seam (C4)
        QualityDecisionObserver observer = new QualityDecisionObserver(snapshot, quality, new SimpleMeterRegistry(), collector);
        ModelRouter r = router("priority", null, observer);
        // R2: a request without an output cap, to a row that declares none, cannot be bounded - never sent
        for (int i = 0; i < 100; i++) {
            r.complete(req(i), Map.of(), new RoutingOutcome.Capture());
        }
        Thread.sleep(200);
        assertThat(altModels).isEmpty();
        assertThat(ledger.log).isEmpty();                         // skipped before any reservation or rate draw
        for (int i = 0; i < 400; i++) {
            ChatCompletionRequest capped = new ChatCompletionRequest("plain", List.of(new ChatMessage("user", "c" + i)),
                    32, null, false);
            assertThat(r.complete(capped, Map.of(), new RoutingOutcome.Capture()).model()).isEqualTo("base-model");
        }
        executor.shutdown();
        assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        assertThat(altModels).hasSize(5);                           // the per-minute cap binds (400 x 0.1 >> 5)
        assertThat(altModels).containsOnly("q-model");
        assertThat(ledger.log.stream().filter(l -> l.equals("reserve ALTERNATIVE"))).hasSize(5);
        // priced at the ADMITTED rates: (5 + 5 tokens) x $0.0005 / 1k = 5 micro-USD
        assertThat(ledger.log.stream().filter(l -> l.equals("settle 5"))).hasSize(5);
        assertThat(collector.recent()).hasSize(5).allMatch(a -> a.status().equals("answered"));
        assertThat(collector.recent().toString()).doesNotContain("SECRET ALTERNATIVE ANSWER");   // content dropped
    }

    @Test
    void aq48_theQualityDecisionRecordNeverPassesABranchProbabilityOffAsTheMarginal() throws Exception {
        DecisionLogRepository repository = Mockito.mock(DecisionLogRepository.class);
        List<DecisionLogEntry> rows = new CopyOnWriteArrayList<>();
        Mockito.doAnswer(inv -> {
            rows.add(inv.getArgument(0));
            return inv.getArgument(0);
        }).when(repository).save(any());
        ObjectMapper json = new ObjectMapper();
        DecisionLogger logger = new DecisionLogger(repository, json, new SimpleMeterRegistry(), 1.0, 64, 1_000);
        try {
            policy("plain", 0.0);
            router("quality-guarded", logger).complete(req(1), Map.of(), new RoutingOutcome.Capture());
            snapshot.install(versionWithEpsilon(2, 0.2));
            ModelRouter exploring = router("quality-guarded", logger);
            for (int i = 0; i < 30; i++) exploring.complete(req(i), Map.of(), new RoutingOutcome.Capture());
            logger.awaitIdle(Duration.ofSeconds(5));
            DecisionLogEntry deterministic = rows.get(0);
            assertThat(deterministic.propensity()).isEqualTo(1.0);
            assertThat(json.readTree(deterministic.context()).get("propensity_kind").asText()).isEqualTo("deterministic");
            for (DecisionLogEntry e : rows.subList(1, rows.size())) {
                JsonNode ctx = json.readTree(e.context());
                assertThat(e.propensity()).isNull();                       // the marginal is unknown with exploration
                assertThat(ctx.get("propensity_kind").asText()).isEqualTo("unknown_marginal");
                assertThat(ctx.get("epsilon").asDouble()).isEqualTo(0.2);
                assertThat(ctx.get("branch").asText()).isIn("cost_first", "explore");
                assertThat(ctx.get("qualified").get(0).asText()).isEqualTo("q-model");
            }
        } finally {
            logger.stop();
        }
    }

    @Test
    void aBaselineServedDecisionHasARecordWithNoBranchProbability() throws Exception {
        // Product defect 1: the baseline branch's record threw (a mixed conditional unboxed a null).
        DecisionLogRepository repository = Mockito.mock(DecisionLogRepository.class);
        List<DecisionLogEntry> rows = new CopyOnWriteArrayList<>();
        Mockito.doAnswer(inv -> {
            rows.add(inv.getArgument(0));
            return inv.getArgument(0);
        }).when(repository).save(any());
        ObjectMapper json = new ObjectMapper();
        DecisionLogger logger = new DecisionLogger(repository, json, new SimpleMeterRegistry(), 1.0, 8, 1_000);
        try {
            QualityPolicyDocument doc = new QualityPolicyDocument(QualityPolicyDocument.SCHEMA,
                    Instant.now().plus(Duration.ofDays(2)), List.of(new QualityPolicyDocument.Profile("p", "plain", true,
                    new QualityPolicyDocument.Rubric("r", "1"), "base-model", List.of(), List.of(),
                    new QualityPolicyDocument.Hints("none", List.of()), new QualityPolicyDocument.Pipeline("group_default", null),
                    new QualityPolicyDocument.Exploration(0.1), List.of())));
            snapshot.install(new QualityPolicyVersion(7, dev.pointsman.gateway.quality.QualityTestPolicies.canonical(doc, registry.snapshot()), "s7", doc.expiresAt(), "t", "t", null));
            assertThat(router("quality-guarded", logger).complete(req(1), Map.of(), new RoutingOutcome.Capture()).model())
                    .isEqualTo("base-model");
            logger.awaitIdle(Duration.ofSeconds(5));
            JsonNode ctx = json.readTree(rows.get(0).context());
            assertThat(ctx.get("branch").asText()).isEqualTo("baseline");
            assertThat(ctx.get("branch_probability").isNull()).isTrue();
            assertThat(rows.get(0).propensity()).isNull();
        } finally {
            logger.stop();
        }
    }

    QualityPolicyVersion versionWithEpsilon(long version, double epsilon) {
        QualityPolicyDocument doc = new QualityPolicyDocument(QualityPolicyDocument.SCHEMA, Instant.now().plus(Duration.ofDays(2)),
                List.of(new QualityPolicyDocument.Profile("p", "plain", true, new QualityPolicyDocument.Rubric("r", "1"),
                        "base-model", List.of(), List.of(), new QualityPolicyDocument.Hints("none", List.of()),
                        new QualityPolicyDocument.Pipeline("group_default", null), new QualityPolicyDocument.Exploration(epsilon),
                        List.of(new QualityPolicyDocument.Qualified("q-model", "v1", UUID.randomUUID().toString(), "s",
                                RegistryDigests.of(registry.snapshot().entry("q-model")), Instant.now().plus(Duration.ofDays(1)))))));
        return new QualityPolicyVersion(version, dev.pointsman.gateway.quality.QualityTestPolicies.canonical(doc, registry.snapshot()), "s" + version, doc.expiresAt(), "t", "t", null);
    }
}
