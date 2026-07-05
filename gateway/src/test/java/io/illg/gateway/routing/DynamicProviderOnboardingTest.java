package io.illg.gateway.routing;

import com.sun.net.httpserver.HttpServer;
import io.illg.gateway.config.CatalogProperties;
import io.illg.gateway.config.ModelAliasProperties;
import io.illg.gateway.config.ProviderProperties;
import io.illg.gateway.config.RoutingProperties;
import io.illg.gateway.exception.ProviderExceptionMapper;
import io.illg.gateway.proxy.DynamicChatModelCache;
import io.illg.gateway.proxy.DynamicProviderFactory;
import io.illg.gateway.proxy.ProviderProbe;
import io.illg.gateway.registry.ModelRegistry;
import io.illg.gateway.registry.RegistrySeed;
import io.illg.gateway.registry.RegistrySnapshot;
import io.illg.gateway.routing.strategy.PriorityStrategy;
import io.illg.gateway.routing.strategy.RoutingStrategyRegistry;
import io.illg.gateway.registry.admin.RegistryAdminService;
import io.illg.gateway.registry.admin.RegistryModelRepository;
import io.illg.gateway.registry.admin.RegistryModelRequest;
import io.illg.gateway.registry.admin.RegistryProviderAdminService;
import io.illg.gateway.registry.admin.RegistryProviderRepository;
import io.illg.gateway.registry.admin.RegistryProviderRequest;
import io.illg.gateway.registry.admin.RegistryProviderResponse;
import io.illg.gateway.registry.admin.RegistryVersionRepository;
import io.illg.gateway.tenancy.AdminAuditor;
import io.illg.gateway.tenancy.PricingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ONBOARDING THE FOUR (design §13) — DeepSeek, Grok, Groq, Gemini-compat — as DATABASE ROWS through
 * the real admin services, then proving the full serving chain wires up with <b>zero vendor code
 * and zero live calls</b>: row → registry snapshot (quirks intact) → routing pattern →
 * {@code ModelRouter.selectPrimary} → the generic adapter, per vendor.
 *
 * <p>Also proves the probe lifecycle on this stack: a loopback-stubbed provider probes {@code ok}
 * (through the same cache/credential/quirk machinery as traffic — including a reasoning-quirked
 * row), an unreachable one records {@code failed: …}, and force-enable ignores both.
 */
@DataJpaTest
@org.springframework.test.context.ActiveProfiles("test")
@org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase(
        replace = org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase.Replace.NONE)
class DynamicProviderOnboardingTest {

    @org.springframework.test.context.DynamicPropertySource
    static void ownDatabase(org.springframework.test.context.DynamicPropertyRegistry registry) {
        // Own H2: the profile's shared named H2 is wiped by any later context boot (create-drop
        // on a shared name) — DB-touching tests bring their own database. Surfaced when the
        // cache-off flip reshuffled the suite's context-boot order.
        registry.add("spring.datasource.url",
                () -> "jdbc:h2:mem:onboarding-test;DB_CLOSE_DELAY=-1;MODE=PostgreSQL");
    }

    @Autowired RegistryProviderRepository providerRepo;
    @Autowired RegistryModelRepository modelRepo;
    @Autowired RegistryVersionRepository versions;
    @Autowired JdbcTemplate jdbc;

    private final DynamicChatModelCache cache = new DynamicChatModelCache(new SimpleMeterRegistry());
    private RegistryProviderAdminService providerAdmin;
    private RegistryAdminService modelAdmin;
    private ModelRegistry registry;
    private DynamicProviderFactory factory;

    @BeforeEach
    void setUp() {
        jdbc.update("delete from registry_version");
        jdbc.update("insert into registry_version (id, version) values (1, 0)");
        AdminAuditor auditor = mock(AdminAuditor.class);
        providerAdmin = new RegistryProviderAdminService(providerRepo, modelRepo, versions,
                auditor, Optional.empty(), Optional.empty(), new ProviderProbe(cache));
        modelAdmin = new RegistryAdminService(modelRepo, providerRepo, versions, auditor,
                Optional.empty(), Optional.empty(), false);
        registry = new ModelRegistry(modelRepo, providerRepo, versions, emptySeed(),
                new SimpleMeterRegistry());
        factory = new DynamicProviderFactory(registry, cache, new ProviderExceptionMapper(List.of()));
    }

    @AfterEach
    void shutDown() {
        cache.shutdown();
    }

    @Test
    void theFourLaunchVendorsOnboardAsRowsAndWireIntoTheRouterWithZeroVendorCode() {
        // ── Onboard: exactly what scripts/onboard-providers.sh sends, minus the network ──
        onboard("deepseek", "https://api.deepseek.com", "env:DEEPSEEK_API_KEY",
                Map.of("reasoningField", "reasoning_content"),
                "deepseek-chat", "^deepseek-");
        onboard("grok", "https://api.x.ai/v1", "env:XAI_API_KEY",
                Map.of(),
                "grok-3", "^grok-");
        onboard("groq", "https://api.groq.com/openai/v1", "env:GROQ_API_KEY",
                Map.of("streamUsage", "stream_options"),
                "llama-3.3-70b-versatile", "^llama-3\\.3");
        onboard("gemini-compat", "https://generativelanguage.googleapis.com/v1beta/openai",
                "env:GEMINI_API_KEY",
                Map.of("errorGrammar", "google", "maxTokensField", "max_completion_tokens"),
                "gemini-2.0-flash", "^gemini-");

        registry.initialLoad();
        RegistrySnapshot snap = registry.snapshot();

        // The rows became data-plane providers, quirks intact.
        assertThat(snap.providers()).containsKeys("deepseek", "grok", "groq", "gemini-compat");
        assertThat(snap.providers().get("deepseek").quirks())
                .containsEntry("reasoningField", "reasoning_content");
        assertThat(snap.providers().get("gemini-compat").quirks())
                .containsEntry("errorGrammar", "google");

        // Each vendor's model routes to ITS generic adapter through the real router — the chain
        // row → pattern → selectPrimary → DynamicProviderSource, no vendor class anywhere.
        ModelRouter router = router();
        router.setDynamicProviderSource(factory);
        for (Map.Entry<String, String> vendorModel : Map.of(
                "deepseek", "deepseek-chat",
                "grok", "grok-3",
                "groq", "llama-3.3-70b-versatile",
                "gemini-compat", "gemini-2.0-flash").entrySet()) {
            LlmProvider primary = router.selectPrimary(vendorModel.getValue());
            assertThat(primary.name())
                    .as("model %s must route to its row-backed provider", vendorModel.getValue())
                    .isEqualTo(vendorModel.getKey());
            assertThat(primary.supports(vendorModel.getValue())).isTrue();
        }

        // Without the source registered, the router falls back exactly as before Phase 2.
        ModelRouter unwired = router();
        assertThat(unwired.selectPrimary("deepseek-chat").name()).isEqualTo("openai");
    }

    @Test
    void theProbeLifecycleWorksThroughTheRealAdapterMachinery() throws IOException {
        // A loopback vendor that answers a 1-token completion — with reasoning, proving the probe
        // rides the same quirk machinery as traffic.
        HttpServer stub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        stub.createContext("/", exchange -> {
            byte[] body = ("{\"id\":\"p\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"m\","
                    + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"x\","
                    + "\"reasoning_content\":\"probe thought\"},\"finish_reason\":\"stop\"}],"
                    + "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        stub.start();
        try {
            UUID healthyId = providerAdmin.create(new RegistryProviderRequest(
                    "probe-ok", "openai_compatible",
                    "http://127.0.0.1:" + stub.getAddress().getPort(), "env:HOME",
                    Map.of("reasoningField", "reasoning_content"), Map.of(), 5_000, false)).id();
            RegistryProviderResponse healthy = providerAdmin.probe(healthyId, "probe-model");
            assertThat(healthy.probeStatus()).isEqualTo("ok");
            assertThat(healthy.probeAt()).isNotNull();

            // An unreachable vendor records WHY it failed…
            UUID deadId = providerAdmin.create(new RegistryProviderRequest(
                    "probe-dead", "openai_compatible", "http://127.0.0.1:9", "env:HOME",
                    Map.of(), Map.of(), 2_000, false)).id();
            RegistryProviderResponse dead = providerAdmin.probe(deadId, "probe-model");
            assertThat(dead.probeStatus()).startsWith("failed: ");

            // …and force-enable is just enable: the failed probe gates nothing.
            RegistryProviderResponse enabled = providerAdmin.update(deadId,
                    new RegistryProviderRequest("probe-dead", "openai_compatible",
                            "http://127.0.0.1:9", "env:HOME", Map.of(), Map.of(), 2_000, true));
            assertThat(enabled.enabled()).isTrue();
            assertThat(enabled.probeStatus()).startsWith("failed: ");
        } finally {
            stub.stop(0);
        }
    }

    // ── Fixtures ──────────────────────────────────────────────────────────────

    /** One vendor = two admin calls: the provider row, then a model bound to it with its pattern. */
    private void onboard(String name, String baseUrl, String credentialRef,
                         Map<String, Object> quirks, String modelId, String pattern) {
        providerAdmin.create(new RegistryProviderRequest(name, "openai_compatible", baseUrl,
                credentialRef, quirks, Map.of(), 30_000, true));
        modelAdmin.create(new RegistryModelRequest(name, modelId, null, null, null, null, null,
                Map.of(), null, List.of(pattern), true, null, null));
    }

    private ModelRouter router() {
        LlmProvider openai = namedProvider("openai");
        LlmProvider anthropic = namedProvider("anthropic");
        LlmProvider ollama = namedProvider("ollama");
        RoutingProperties routing = new RoutingProperties(List.of(), "openai");
        return new ModelRouter(
                List.of(openai, anthropic, ollama),
                new StaticRulesRouter(registry, routing),
                CircuitBreakerRegistry.ofDefaults(),
                RetryRegistry.of(RetryConfig.custom().maxAttempts(1).build()),
                registry,
                io.illg.gateway.registry.TestRegistries.aliasResolver(new ModelAliasProperties(Map.of())),
                new CandidateResolver(routing, new WhenExpressionEvaluator()),
                new RoutingStrategyRegistry(List.of(new PriorityStrategy()), "priority"),
                new DeploymentRegistry(),
                new RouteFilterChain(List.of(), ""),
                new ProviderHealthRegistry(routing),
                new CooldownCache(Optional.empty(), 5),
                null, null, null,
                TestLadders.ladder(new CandidateResolver(routing, new WhenExpressionEvaluator())));
    }

    private static LlmProvider namedProvider(String name) {
        LlmProvider provider = mock(LlmProvider.class);
        when(provider.name()).thenReturn(name);
        return provider;
    }

    private static RegistrySeed emptySeed() {
        return new RegistrySeed(new CatalogProperties(Map.of()), new PricingProperties(Map.of()),
                new ModelAliasProperties(Map.of()),
                new RoutingProperties(List.of(), "openai", Map.of(), null, null, null, false, Map.of()),
                new ProviderProperties("gpt-4o-mini", "claude-haiku-4-5", "llama3.2"));
    }
}
