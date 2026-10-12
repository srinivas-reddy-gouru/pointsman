package dev.pointsman.gateway.routing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.config.CatalogProperties;
import dev.pointsman.gateway.config.ModelAliasProperties;
import dev.pointsman.gateway.config.ProviderProperties;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.exception.ProviderExceptionMapper;
import dev.pointsman.gateway.identity.EffectiveAllowSetCalculator;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.proxy.DynamicChatModelCache;
import dev.pointsman.gateway.proxy.DynamicProviderFactory;
import dev.pointsman.gateway.proxy.OpenAiCompatibleProvider;
import dev.pointsman.gateway.quality.QualityProperties;
import dev.pointsman.gateway.quality.policy.QualityPolicyDocument;
import dev.pointsman.gateway.quality.policy.QualityPolicySnapshot;
import dev.pointsman.gateway.quality.policy.QualityPolicyVersion;
import dev.pointsman.gateway.quality.policy.QualityPolicyVersionRepository;
import dev.pointsman.gateway.quality.policy.RegistryDigests;
import dev.pointsman.gateway.quality.routing.QualityGuardedStrategy;
import dev.pointsman.gateway.quality.routing.QualityLabelCounts;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySeed;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.registry.admin.RegistryModel;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProvider;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.registry.admin.RegistryVersionRepository;
import dev.pointsman.gateway.registry.admin.TestIds;
import dev.pointsman.gateway.routing.strategy.RoutingStrategy;
import dev.pointsman.gateway.routing.strategy.RoutingStrategyRegistry;
import dev.pointsman.gateway.tenancy.PricingProperties;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.random.RandomGenerator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Review 72 F2 through the REAL router, the REAL quality-guarded strategy, the REAL registry (its own build and reload)
 * and the REAL row-backed adapter against a loopback upstream: a registry reload that lands AFTER the quality decision
 * qualified {@code mini@low} but BEFORE the adapter serializes the request must never put {@code mini@high} on the wire
 * under that qualification. The deterministic barrier is the adapter's serialization probe, which performs the reload
 * synchronously inside the window. Accepted outcomes: the validated setting, or an explicit refusal and a safe
 * redecision (here: the attempt is refused before sending and the constrained ladder serves the declared baseline).
 * Sync and stream; plus the accounting of the refused attempt (not sent, not retried, not a breaker fault).
 */
class GenerationBindingRouterTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID ROW_ID = UUID.randomUUID();
    private static final Instant NOW = Instant.now();

    private HttpServer stub;
    private final List<JsonNode> bodies = new CopyOnWriteArrayList<>();
    private final RegistryModelRepository models = mock(RegistryModelRepository.class);
    private final RegistryProviderRepository providerRepo = mock(RegistryProviderRepository.class);
    private final RegistryVersionRepository versions = mock(RegistryVersionRepository.class);
    private final DynamicChatModelCache chatModels = new DynamicChatModelCache(new SimpleMeterRegistry());
    private final CircuitBreakerRegistry breakers = CircuitBreakerRegistry.ofDefaults();
    private final CooldownCache cooldown = new CooldownCache(Optional.empty(), 5);
    private final DeploymentRegistry deployments = new DeploymentRegistry();
    private ModelRegistry registry;
    private RegistryModel mini;
    private QualityPolicySnapshot policy;

    @BeforeEach
    void setUp() throws IOException {
        stub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        stub.createContext("/", this::handle);
        stub.start();
        RegistryProvider row = TestIds.provider(ROW_ID, "bound", "openai_compatible");
        row.setBaseUrl("http://127.0.0.1:" + stub.getAddress().getPort());
        row.setCredentialRef("env:HOME");
        when(providerRepo.findAll()).thenReturn(List.of(row));
        mini = model("mini-m", "low");
        RegistryModel base = model("base-m", null);
        when(models.findAllByEnabledTrue()).thenReturn(List.of(mini, base));
        when(versions.currentVersion()).thenReturn(Optional.of(1L));
        registry = new ModelRegistry(models, providerRepo, versions, seed(), new SimpleMeterRegistry());
        registry.initialLoad();
        policy = new QualityPolicySnapshot(Mockito.mock(QualityPolicyVersionRepository.class), QualityProperties.defaults(), null);
        installPolicy();
    }

    @AfterEach
    void tearDown() {
        OpenAiCompatibleProvider.setBeforeSerializationProbe(null);
        chatModels.shutdown();
        stub.stop(0);
    }

    // ── F2: the reload between decision and serialization ───────────────────

    @Test
    void syncPositiveControl_theQualifiedModelIsSerializedWithTheValidatedEffort() {
        ChatCompletionResponse served = router().complete(request(false), Map.of(), new RoutingOutcome.Capture(), pipeline());
        assertThat(served.model()).isEqualTo("mini-m");
        assertThat(bodies).hasSize(1);
        assertThat(bodies.get(0).path("reasoning_effort").asText()).isEqualTo("low");
    }

    @Test
    void syncReloadAfterValidationNeverDispatchesTheUnqualifiedSetting() {
        AtomicInteger probes = reloadToHighOnFirstSerialization();
        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();
        ChatCompletionResponse served = router().complete(request(false), Map.of(), capture, pipeline());

        assertThat(probes.get()).as("the reload ran inside the window").isGreaterThanOrEqualTo(1);
        assertThat(bodies).as("nothing left the gateway at the unqualified setting")
                .noneMatch(b -> "high".equals(b.path("reasoning_effort").asText()));
        assertThat(bodies).as("the changed attempt was refused before sending").noneMatch(b -> "mini-m".equals(b.path("model").asText()));
        assertThat(served.model()).as("the constrained ladder's safe redecision: the declared baseline").isEqualTo("base-m");
        assertThat(capture.get().armId()).isEqualTo("bound:base-m");
        assertThat(capture.ladder().attemptedModels()).containsExactly("mini-m", "base-m");
    }

    @Test
    void streamReloadAfterValidationNeverDispatchesTheUnqualifiedSetting() {
        AtomicInteger probes = reloadToHighOnFirstSerialization();
        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();
        List<ChatChunk> chunks = router().stream(request(true), Map.of(), capture, pipeline())
                .collectList().block(Duration.ofSeconds(10));

        assertThat(probes.get()).isGreaterThanOrEqualTo(1);
        assertThat(bodies).noneMatch(b -> "high".equals(b.path("reasoning_effort").asText()));
        assertThat(bodies).noneMatch(b -> "mini-m".equals(b.path("model").asText()));
        assertThat(chunks).extracting(ChatChunk::model).containsOnly("base-m");
        assertThat(capture.ladder().attemptedModels()).containsExactly("mini-m", "base-m");
    }

    @Test
    void streamPositiveControl_theValidatedEffortRidesTheStream() {
        router().stream(request(true), Map.of(), new RoutingOutcome.Capture(), pipeline())
                .collectList().block(Duration.ofSeconds(10));
        assertThat(bodies).hasSize(1);
        assertThat(bodies.get(0).path("model").asText()).isEqualTo("mini-m");
        assertThat(bodies.get(0).path("reasoning_effort").asText()).isEqualTo("low");
    }

    // ── 6: the refused attempt's accounting after the changed control flow ──

    @Test
    void theRefusedAttemptIsNotSentNotRetriedNotABreakerFaultAndReleasesItsSlot() {
        reloadToHighOnFirstSerialization();
        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();
        // a retry budget of 3: a refusal before sending must not use it (connect-only retry excludes refused-unsent)
        ModelRouter router = router(RetryRegistry.of(RetryConfig.custom().maxAttempts(3)
                .waitDuration(Duration.ofMillis(1)).build()));
        router.complete(request(false), Map.of(), capture, pipeline());

        assertThat(capture.failedAttempts()).as("a configuration change is no evidence against the arm: no penalty")
                .isEmpty();
        assertThat(bodies).as("exactly one send: the baseline; the refused attempt was never sent nor retried").hasSize(1);
        CircuitBreaker.Metrics m = breakers.circuitBreaker("bound").getMetrics();
        assertThat(m.getNumberOfFailedCalls()).as("a configuration change is not the provider's health").isZero();
        assertThat(breakers.circuitBreaker("bound").getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(deployments.inFlight("bound:mini-m")).as("the refused attempt's slot is released").isZero();
        assertThat(deployments.inFlight("bound:base-m")).isZero();
    }

    @Test
    void theRefusalIsClassifiedAsAPreDispatchConfigurationChangeNotAProviderFault() {
        RuntimeException refusal = new dev.pointsman.gateway.exception.ProviderUnavailableException("bound", "mini-m",
                new SingleAttemptDispatch.NotDispatchedException(AttemptBinding.CONFIGURATION_CHANGED));
        assertThat(BreakerRecordingConfig.isRetryableFault(refusal)).as("never a breaker fault").isFalse();
        assertThat(SingleAttemptDispatch.refusedBeforeSending(refusal)).as("never retried as a send").isTrue();
        RuntimeException unbuildable = new dev.pointsman.gateway.exception.ProviderUnavailableException("bound", "mini-m",
                new SingleAttemptDispatch.NotDispatchedException("adapter_unbuildable"));
        assertThat(BreakerRecordingConfig.isRetryableFault(unbuildable))
                .as("discrimination: an unbuildable adapter IS still a provider-health fault").isTrue();
    }

    /**
     * The decision must judge the PINNED snapshot, not a live read (A-B-A). Admitted under mini@HIGH (unqualified: the
     * evidence is for low), the registry flips to LOW before routing and back to HIGH inside the serialization window.
     * A decision that read the live LOW row would qualify mini, and the dispatch check would then pass (the live row
     * is HIGH again, equal to the pin) - sending HIGH under a LOW qualification. Judging the pin keeps mini stale.
     */
    @Test
    void theDecisionJudgesThePinnedSnapshotSoAnABAReloadCannotQualifyAnUnevaluatedSetting() {
        setEffort("high", 2L);
        PipelineContext admittedHigh = pipeline();          // pinned: mini@high
        setEffort("low", 3L);                               // live at decision time: mini@low (the qualified digest)
        AtomicInteger probes = new AtomicInteger();
        OpenAiCompatibleProvider.setBeforeSerializationProbe(() -> {
            if (probes.getAndIncrement() == 0) {
                setEffort("high", 4L);                      // back to the pin's configuration before serialization
            }
        });
        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();
        ChatCompletionResponse served = router().complete(request(false), Map.of(), capture, admittedHigh);
        assertThat(bodies).noneMatch(b -> "mini-m".equals(b.path("model").asText()));
        assertThat(served.model()).isEqualTo("base-m");
        assertThat(capture.get().provenance()).isEqualTo("quality:baseline:evidence_stale");
    }

    private void setEffort(String effort, long version) {
        Map<String, Object> caps = new HashMap<>(mini.getCapabilities());
        caps.put("reasoning_effort", effort);
        mini.setCapabilities(caps);
        when(versions.currentVersion()).thenReturn(Optional.of(version));
        registry.reload();
    }

    // ── Fixtures ──────────────────────────────────────────────────────────────

    /** The deterministic barrier: the FIRST serialization (the qualified model's) reloads the registry to high. */
    private AtomicInteger reloadToHighOnFirstSerialization() {
        AtomicInteger probes = new AtomicInteger();
        OpenAiCompatibleProvider.setBeforeSerializationProbe(() -> {
            if (probes.getAndIncrement() == 0) {
                Map<String, Object> caps = new HashMap<>(mini.getCapabilities());
                caps.put("reasoning_effort", "high");
                mini.setCapabilities(caps);
                when(versions.currentVersion()).thenReturn(Optional.of(2L));
                registry.reload();
            }
        });
        return probes;
    }

    private void installPolicy() {
        RegistrySnapshot snap = registry.snapshot();
        List<QualityPolicyDocument.Qualified> q = List.of(new QualityPolicyDocument.Qualified("mini-m", "v1",
                UUID.randomUUID().toString(), "s", RegistryDigests.of(snap.entry("mini-m")), NOW.plus(Duration.ofDays(1))));
        QualityPolicyDocument doc = new QualityPolicyDocument(QualityPolicyDocument.SCHEMA, NOW.plus(Duration.ofDays(2)),
                List.of(new QualityPolicyDocument.Profile("p", "qg", true, new QualityPolicyDocument.Rubric("r", "1"),
                        "base-m", List.of(), List.of(), new QualityPolicyDocument.Hints("none", List.of()),
                        new QualityPolicyDocument.Pipeline("group_default", null),
                        new QualityPolicyDocument.Exploration(0.0), q)));
        policy.install(new QualityPolicyVersion(1, dev.pointsman.gateway.quality.QualityTestPolicies.canonical(doc, snap),
                "s1", doc.expiresAt(), "t", "t", null));
    }

    private ModelRouter router() {
        return router(RetryRegistry.of(RetryConfig.custom().maxAttempts(1).build()));
    }

    private ModelRouter router(RetryRegistry retries) {
        RoutingProperties.ModelGroup group = new RoutingProperties.ModelGroup("quality-guarded", List.of(
                new RoutingProperties.Candidate("bound", "mini-m", 1),
                new RoutingProperties.Candidate("bound", "base-m", 1)), null, null, null, null, false);
        RoutingProperties props = new RoutingProperties(List.of(), "bound", Map.of("qg", group));
        CandidateResolver resolver = new CandidateResolver(props, new WhenExpressionEvaluator());
        RouteFilterChain chain = new RouteFilterChain(List.of(
                new HealthFilter(breakers, cooldown, ProviderCredentialPool.deploymentOnly(cooldown))), "");
        List<RoutingStrategy> strategies = List.of(new QualityGuardedStrategy(policy, registry, QualityLabelCounts.NONE,
                new SimpleMeterRegistry(), Instant::now, () -> RandomGenerator.of("L64X128MixRandom")));
        LlmProvider bound = new DynamicProviderFactory(registry, chatModels, new ProviderExceptionMapper(List.of()))
                .forName("bound").orElseThrow();
        return new ModelRouter(List.of(bound), breakers, retries, resolver,
                new RoutingStrategyRegistry(strategies, "quality-guarded"), deployments, chain,
                new ProviderHealthRegistry(new RoutingProperties(List.of(), "bound")), cooldown,
                null, null, null, TestLadders.ladder(resolver, cooldown));
    }

    /** Production-shaped: the snapshot pinned at admission, A* over it, a group route set. */
    private PipelineContext pipeline() {
        RegistrySnapshot snapshot = registry.snapshot();
        IdentityBundle anon = dev.pointsman.gateway.identity.TestBundles.bundle(null, true, null, null, null,
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, null);
        return new PipelineContext(snapshot, new EffectiveAllowSetCalculator(true).compute(anon, snapshot), Requirements.none(),
                new ResolutionOutcome.RouteSet("qg", List.of("mini-m", "base-m"), ResolutionOutcome.Reason.TIER,
                        new ResolutionOutcome.Disclosure("qg", "qg", List.of(ResolutionOutcome.Reason.TIER))));
    }

    private static ChatCompletionRequest request(boolean stream) {
        return new ChatCompletionRequest("qg", List.of(new ChatMessage("user", "two plus two")), 64, null, stream);
    }

    private static RegistryModel model(String id, String effort) {
        RegistryModel m = new RegistryModel(ROW_ID, id);
        m.setEnabled(true);
        m.setInputPer1k(new BigDecimal("0.001"));
        m.setOutputPer1k(new BigDecimal("0.002"));
        m.setContextWindow(128_000);
        Map<String, Object> caps = new HashMap<>(Map.of("token_encoding", "o200k_base"));
        if (effort != null) {
            caps.put("reasoning_effort", effort);
        }
        m.setCapabilities(caps);
        return m;
    }

    private static RegistrySeed seed() {
        var catalog = new CatalogProperties(Map.of());
        var pricing = new PricingProperties(Map.of());
        var aliases = new ModelAliasProperties(Map.of());
        var routing = new RoutingProperties(List.of(), "bound", Map.of(), null, null, null, false, Map.of());
        var providers = new ProviderProperties("gpt-4o-mini", "claude-haiku-4-5", "llama3.2");
        return new RegistrySeed(catalog, pricing, aliases, routing, providers);
    }

    private void handle(HttpExchange exchange) throws IOException {
        byte[] raw = exchange.getRequestBody().readAllBytes();
        JsonNode body = JSON.readTree(raw);
        bodies.add(body);
        String model = body.path("model").asText();
        if (body.path("stream").asBoolean()) {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                sse(out, "{\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"" + model + "\","
                        + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"4\"},\"finish_reason\":null}]}");
                sse(out, "{\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"" + model + "\","
                        + "\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],"
                        + "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":1,\"total_tokens\":4}}");
                sse(out, "[DONE]");
            }
            return;
        }
        byte[] ok = ("{\"id\":\"x\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"" + model + "\","
                + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"4\"},\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":1,\"total_tokens\":4}}").getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, ok.length);
        exchange.getResponseBody().write(ok);
        exchange.close();
    }

    private static void sse(OutputStream out, String data) throws IOException {
        out.write(("data: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

}
