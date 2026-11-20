package dev.pointsman.gateway.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.tenancy.PricingProperties;
import dev.pointsman.gateway.guardrail.GuardrailContext;
import dev.pointsman.gateway.guardrail.GuardrailDecision;
import dev.pointsman.gateway.guardrail.Stage;
import dev.pointsman.gateway.guardrail.rules.BlockedPatternProperties;
import dev.pointsman.gateway.guardrail.rules.BlockedPatternRule;
import dev.pointsman.gateway.routing.CooldownCache;
import dev.pointsman.gateway.routing.HealthFilter;
import dev.pointsman.gateway.routing.ProviderCredentialPool;
import dev.pointsman.gateway.routing.RoutingOutcome;
import dev.pointsman.gateway.routing.bandit.BanditStrategy;
import dev.pointsman.gateway.routing.bandit.PolicyClient;
import dev.pointsman.gateway.routing.bandit.RewardComputer;
import dev.pointsman.gateway.routing.bandit.RewardProperties;
import dev.pointsman.gateway.routing.bandit.RewardReporter;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.registry.TestRegistries;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * M-DEGRADED-IS-COUNTED, and M-COUNTED-IS-SCRAPED.
 *
 * <p>The audit (2026-09-03) named the deepest blindness: every fail-open path returns the happy
 * value, and the suite asserts happy values, so a test passes whether the degradation happened
 * or not. These pins take the four paths the findings file names, drive each into its degraded
 * branch, and assert two things the happy assertion never could: the meter moved, and the meter
 * is on the Prometheus SCRAPE under its rendered name - because a counter that exists is not a
 * counter anyone sees, and the audit found 29 registered meters no test had ever named.
 *
 * <p>The registry here is a real {@link PrometheusMeterRegistry}, not the simple one 64 other
 * tests use, so the rendered name (Prometheus appends {@code _total} to counters and strips it
 * from nothing else) is asserted rather than assumed - the {@code pointsman_provider_credential}
 * finding was a name asserted against the registry and never against the scrape.
 */
class DegradationIsCountedTest {

    private final PrometheusMeterRegistry prom = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);

    private String scrape() {
        return prom.scrape();
    }

    @Test
    @DisplayName("a regex skipped for tripping the ReDoS budget is counted, by rule and pattern, on the scrape")
    void theRegexSkipIsCounted() {
        BlockedPatternRule rule = new BlockedPatternRule(
                new BlockedPatternProperties(true, "enforce", List.of("(a+)+$")), 10L);
        rule.setMeterRegistry(prom);
        var ctx = new GuardrailContext(Stage.INPUT, new ChatCompletionRequest("gpt-4o-mini",
                List.of(new ChatMessage("user", "a".repeat(60) + "!")), 256, 0.5, false), null, "_anon");

        assertThat(rule.inspect(ctx)).as("fail-open for that pattern, as ruled").isEqualTo(GuardrailDecision.ALLOW);

        assertThat(prom.get("pointsman.guardrail.degraded").tag("rule", "blocked-pattern")
                .tag("reason", "regex_aborted").tag("pattern", "0").counter().count()).isEqualTo(1.0);
        assertThat(scrape()).contains("pointsman_guardrail_degraded_total{")
                .contains("reason=\"regex_aborted\"").contains("rule=\"blocked-pattern\"");
    }

    @Test
    @DisplayName("a candidate dropped by the health filter is counted by cause, on the scrape")
    void theHealthExclusionIsCounted() {
        CooldownCache cooldown = new CooldownCache(Optional.empty(), 5);
        HealthFilter filter = new HealthFilter(CircuitBreakerRegistry.ofDefaults(), cooldown,
                ProviderCredentialPool.deploymentOnly(cooldown), prom);
        RouteCandidate kimi = RouteCandidate.of("kimi", "kimi-k2.6");
        RouteCandidate tail = RouteCandidate.of("openai", "gpt-4o-mini");
        cooldown.cooldown(kimi.id());

        ChatCompletionRequest request = new ChatCompletionRequest("kimi-k2.6",
                List.of(new ChatMessage("user", "hello")), null, null, false);
        dev.pointsman.gateway.routing.PipelineContext pipeline = new dev.pointsman.gateway.routing.PipelineContext(
                null, null, null, new dev.pointsman.gateway.routing.ResolutionOutcome.Target("kimi-k2.6",
                        dev.pointsman.gateway.routing.ResolutionOutcome.Reason.EXACT,
                        new dev.pointsman.gateway.routing.ResolutionOutcome.Disclosure("kimi-k2.6", "kimi-k2.6",
                                List.of(dev.pointsman.gateway.routing.ResolutionOutcome.Reason.EXACT))));
        List<RouteCandidate> out = filter.apply(List.of(kimi, tail),
                new dev.pointsman.gateway.routing.RouteContext(request, "kimi-k2.6", pipeline,
                        dev.pointsman.gateway.api.RouteDirectives.DEFAULTS));

        assertThat(out).containsExactly(tail);
        assertThat(prom.get("pointsman.routing.health_excluded").tag("cause", "cooldown")
                .tag("provider", "kimi").counter().count()).isEqualTo(1.0);
        assertThat(scrape()).contains("pointsman_routing_health_excluded_total{")
                .contains("cause=\"cooldown\"").contains("provider=\"kimi\"");
    }

    @Test
    @DisplayName("a capability stripped from a row because its adapter cannot honour it is counted, on the scrape")
    void theStrippedCapabilityIsCounted() {
        var models = mock(dev.pointsman.gateway.registry.admin.RegistryModelRepository.class);
        var providerRepo = mock(dev.pointsman.gateway.registry.admin.RegistryProviderRepository.class);
        var versions = mock(dev.pointsman.gateway.registry.admin.RegistryVersionRepository.class);
        java.util.UUID anthropicId = java.util.UUID.randomUUID();
        when(providerRepo.findAll()).thenReturn(List.of(
                dev.pointsman.gateway.registry.admin.TestIds.provider(anthropicId, "anthropic", "anthropic")));
        var claude = new dev.pointsman.gateway.registry.admin.RegistryModel(anthropicId, "claude-sonnet-4-5");
        claude.setEnabled(true);
        claude.setCapabilities(Map.of("features", List.of("tools")));
        when(models.findAllByEnabledTrue()).thenReturn(List.of(claude));
        when(versions.currentVersion()).thenReturn(Optional.of(3L));
        var anthropic = mock(dev.pointsman.gateway.routing.LlmProvider.class);
        when(anthropic.name()).thenReturn("anthropic");
        when(anthropic.capabilities()).thenReturn(dev.pointsman.gateway.registry.AdapterCapabilities.textOnly());
        var seed = new dev.pointsman.gateway.registry.RegistrySeed(
                new dev.pointsman.gateway.config.CatalogProperties(Map.of()),
                new PricingProperties(Map.of()),
                new dev.pointsman.gateway.config.ModelAliasProperties(Map.of()),
                new dev.pointsman.gateway.config.RoutingProperties(List.of(), "openai"),
                new dev.pointsman.gateway.config.ProviderProperties("gpt-4o-mini", "claude-haiku-4-5", "llama3.2"));
        var registry = new dev.pointsman.gateway.registry.ModelRegistry(models, providerRepo, versions, seed, prom);
        registry.setAdapterCapabilities(dev.pointsman.gateway.registry.AdapterCapabilityDirectory.of(List.of(anthropic)));

        registry.initialLoad();

        assertThat(prom.get("gateway.registry.capability_stripped").tag("provider", "anthropic")
                .tag("capability", "tools").counter().count()).isEqualTo(1.0);
        assertThat(scrape()).contains("gateway_registry_capability_stripped_total{")
                .contains("provider=\"anthropic\"").contains("capability=\"tools\"");
    }

    @Test
    @DisplayName("a reserved dispatch header stored on a provider row is stripped at build, counted, on the scrape")
    void theReservedHeaderStrippedFromARowIsCounted() {
        var models = mock(dev.pointsman.gateway.registry.admin.RegistryModelRepository.class);
        var providerRepo = mock(dev.pointsman.gateway.registry.admin.RegistryProviderRepository.class);
        var versions = mock(dev.pointsman.gateway.registry.admin.RegistryVersionRepository.class);
        java.util.UUID rowId = java.util.UUID.randomUUID();
        var row = dev.pointsman.gateway.registry.admin.TestIds.provider(rowId, "legacy-row", "openai_compatible");
        row.setExtraHeaders(Map.of("X-Pointsman-Dispatch-Id", "stored-before-reservation", "X-Tenant-Route", "keep-me"));
        when(providerRepo.findAll()).thenReturn(List.of(row));
        // An enabled model makes the database registry authoritative (with none, the seed snapshot stands in).
        var legacyModel = new dev.pointsman.gateway.registry.admin.RegistryModel(rowId, "legacy-model");
        legacyModel.setEnabled(true);
        when(models.findAllByEnabledTrue()).thenReturn(List.of(legacyModel));
        when(versions.currentVersion()).thenReturn(Optional.of(4L));
        var seed = new dev.pointsman.gateway.registry.RegistrySeed(
                new dev.pointsman.gateway.config.CatalogProperties(Map.of()),
                new PricingProperties(Map.of()),
                new dev.pointsman.gateway.config.ModelAliasProperties(Map.of()),
                new dev.pointsman.gateway.config.RoutingProperties(List.of(), "openai"),
                new dev.pointsman.gateway.config.ProviderProperties("gpt-4o-mini", "claude-haiku-4-5", "llama3.2"));
        var registry = new dev.pointsman.gateway.registry.ModelRegistry(models, providerRepo, versions, seed, prom);

        registry.initialLoad();

        assertThat(registry.snapshot().providers().get("legacy-row").extraHeaders())
                .as("the reserved header is never sent from the row; the row's other headers are kept")
                .containsOnlyKeys("X-Tenant-Route");
        assertThat(prom.get("gateway.registry.reserved_header_stripped").tag("provider", "legacy-row")
                .tag("header", "x-pointsman-dispatch-id").counter().count()).isEqualTo(1.0);
        assertThat(scrape()).contains("gateway_registry_reserved_header_stripped_total{")
                .contains("provider=\"legacy-row\"");
    }

    @Test
    @DisplayName("a reward computed for an unpriced arm is counted, on the scrape")
    void theUnpricedRewardIsCounted() {
        RewardReporter reporter = new RewardReporter(
                mock(PolicyClient.class),
                new RewardComputer(new RewardProperties(2000L, 1.0, null, null, null)),
                TestRegistries.ofPricing(new PricingProperties(Map.of())),
                null,
                new RewardProperties(2000L, 1.0, null, null, null),
                Optional.empty(),
                GatewayTracing.disabled(),
                prom,
                100, 3, 1, 1_000, 15, 1_000);
        RoutingOutcome outcome = new RoutingOutcome("gw-d-9", System.currentTimeMillis(),
                "anthropic:claude-haiku-4-5", BanditStrategy.NAME,
                "tenant-42:code", BanditStrategy.PROVENANCE_UNIFORM_PRIOR, null);

        reporter.reportAsync(outcome, 120L, "claude-haiku-4-5", new Usage(10, 5, 15), "stop", null);
        reporter.awaitIdle(java.time.Duration.ofSeconds(5));

        assertThat(prom.get("pointsman.bandit.reward.unpriced_arm").tag("model", "claude-haiku-4-5")
                .counter().count()).isEqualTo(1.0);
        assertThat(scrape()).contains("pointsman_bandit_reward_unpriced_arm_total{model=\"claude-haiku-4-5\"}");
    }

    @Test
    @DisplayName("M-2: the uncorrelated counter survives the fix and reads zero on the scrape when correlation succeeds")
    void theUncorrelatedFeedbackCounterIsOnTheScrape() {
        var seal = new dev.pointsman.gateway.routing.bandit.DecisionEnvelopeSeal("estate-pepper", 15);
        java.util.UUID caller = java.util.UUID.fromString("00000000-0000-0000-0000-0000000000aa");
        RewardReporter deciding = reporterOn(prom, seal);
        RoutingOutcome outcome = new RoutingOutcome("gw-m2-scrape", System.currentTimeMillis(),
                "anthropic:claude-haiku-4-5", BanditStrategy.NAME, "tenant-42:code",
                BanditStrategy.PROVENANCE_POSTERIOR, null);
        String receipt = deciding.sealDecision(outcome, caller).orElseThrow();

        // a DIFFERENT instance, empty memo - the 1-in-N case that used to drop the rating
        RewardReporter other = reporterOn(prom, seal);
        assertThat(other.reportFeedback(receipt, 1.0, caller)).isTrue();

        assertThat(prom.get("gateway.bandit.feedback.uncorrelated").counter().count())
                .as("a correlation that now succeeds leaves it at zero - a better signal than removing it")
                .isEqualTo(0.0);
        assertThat(scrape())
                .as("and the observable is still rendered, so an operator can watch it")
                .contains("gateway_bandit_feedback_uncorrelated_total");

        // it still counts what it is for: an id nobody can attribute
        assertThat(other.reportFeedback("gw-not-a-decision", 1.0, caller)).isFalse();
        assertThat(prom.get("gateway.bandit.feedback.uncorrelated").counter().count()).isEqualTo(1.0);
    }

    private RewardReporter reporterOn(PrometheusMeterRegistry meters,
                                      dev.pointsman.gateway.routing.bandit.DecisionEnvelopeSeal seal) {
        RewardReporter reporter = new RewardReporter(
                mock(PolicyClient.class),
                new RewardComputer(new RewardProperties(2000L, 1.0, null, null, null)),
                TestRegistries.ofPricing(new PricingProperties(Map.of())),
                null,
                new RewardProperties(2000L, 1.0, null, null, null),
                Optional.empty(),
                GatewayTracing.disabled(),
                meters,
                100, 3, 1, 1_000, 15, 1_000);
        reporter.setEnvelopeSeal(seal);
        return reporter;
    }
}
