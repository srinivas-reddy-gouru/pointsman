package dev.pointsman.gateway.registry;

import dev.pointsman.gateway.config.CatalogProperties;
import dev.pointsman.gateway.config.ModelAliasProperties;
import dev.pointsman.gateway.config.ProviderProperties;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.registry.admin.RegistryModel;
import dev.pointsman.gateway.registry.admin.RegistryProvider;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.registry.admin.TestIds;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryVersionRepository;
import dev.pointsman.gateway.tenancy.PricingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The load-bearing correctness property of the registry's data plane: {@code snapshot()} is pure
 * memory, and NOTHING that goes wrong during a reload — database down, a row that no longer builds,
 * an accidental registry wipe — may take it down or null it. Stale-but-serving beats down.
 *
 * <p>Deterministic: repositories are stubs; the yaml seed comes from hand-built properties records.
 */
class ModelRegistryTest {

    private static final java.util.UUID OPENAI_ID = java.util.UUID.randomUUID();

    private final RegistryModelRepository models = mock(RegistryModelRepository.class);
    private final RegistryProviderRepository providerRepo = mock(RegistryProviderRepository.class);
    private final RegistryVersionRepository versions = mock(RegistryVersionRepository.class);
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private ModelRegistry registry;

    @BeforeEach
    void wire() {
        when(providerRepo.findAll()).thenReturn(List.of(
                TestIds.provider(OPENAI_ID, "openai", "openai")));
        registry = new ModelRegistry(models, providerRepo, versions, yamlSeed(), metrics);
    }

    // ── The healthy path ──────────────────────────────────────────────────────

    @Test
    void reloadBuildsTheDataPlaneViewFromEnabledRows() {
        when(models.findAllByEnabledTrue()).thenReturn(List.of(dbRow()));
        when(versions.currentVersion()).thenReturn(Optional.of(7L));

        registry.initialLoad();
        RegistrySnapshot snap = registry.snapshot();

        assertThat(snap.version()).isEqualTo(7L);
        assertThat(snap.isSeed()).isFalse();
        assertThat(snap.entry("gpt-db").inputPer1k()).isEqualByComparingTo("0.000150");
        assertThat(snap.resolve("db-alias")).isEqualTo("gpt-db");         // alias → canonical
        assertThat(snap.entry("db-alias").provider()).isEqualTo("openai");
        assertThat(snap.providerFallbacks()).containsEntry("openai", "gpt-4o-mini"); // yaml-sourced (Phase 1)
        assertThat(gauge()).isEqualTo(7.0);
    }

    // ── Fail-static: reload failures NEVER touch the serving snapshot ─────────

    @Test
    void aThrowingReloadKeepsTheLastGoodSnapshot() {
        when(models.findAllByEnabledTrue()).thenReturn(List.of(dbRow()));
        when(versions.currentVersion()).thenReturn(Optional.of(7L));
        registry.initialLoad();
        RegistrySnapshot good = registry.snapshot();

        when(models.findAllByEnabledTrue()).thenThrow(new RuntimeException("db down"));
        registry.reload();                                    // must not throw, must not swap

        assertThat(registry.snapshot()).isSameAs(good);       // the EXACT prior snapshot, not a rebuild
        assertThat(gauge()).isEqualTo(7.0);
    }

    @Test
    void aDuplicateAliasAcrossRowsKeepsTheLastGoodSnapshot() {
        when(models.findAllByEnabledTrue()).thenReturn(List.of(dbRow()));
        when(versions.currentVersion()).thenReturn(Optional.of(7L));
        registry.initialLoad();
        RegistrySnapshot good = registry.snapshot();

        RegistryModel clash = dbRow();
        clash.setModelId("gpt-other");
        clash.setAliases(List.of("db-alias"));                // same alias, different model
        when(models.findAllByEnabledTrue()).thenReturn(List.of(dbRow(), clash));
        registry.reload();

        assertThat(registry.snapshot()).isSameAs(good);
    }

    /**
     * Review finding 8.4, the second half. A reload that fails forever with nothing but an ERROR
     * line is its own defect: a stale data plane looked exactly like a healthy one on every
     * dashboard. Fail-static stays; it now counts, and a gauge says whether the LAST reload failed
     * so the condition is visible for as long as it lasts, not only at the moment it began.
     */
    @Test
    void aFailedReloadIsCountedAndTheStaleStateIsVisibleUntilAReloadSucceeds() {
        java.util.UUID azureId = java.util.UUID.randomUUID();
        when(providerRepo.findAll()).thenReturn(List.of(
                TestIds.provider(OPENAI_ID, "openai", "openai"),
                TestIds.provider(azureId, "azure-openai", "openai_compatible")));
        when(models.findAllByEnabledTrue()).thenReturn(List.of(dbRow()));
        when(versions.currentVersion()).thenReturn(Optional.of(7L));
        registry.initialLoad();
        RegistrySnapshot good = registry.snapshot();
        assertThat(metrics.get("gateway.registry.reload.stale").gauge().value()).isEqualTo(0.0);

        RegistryModel duplicate = new RegistryModel(azureId, "gpt-db");    // the 8.4 row: same id, other provider
        duplicate.setEnabled(true);
        when(models.findAllByEnabledTrue()).thenReturn(List.of(dbRow(), duplicate));
        registry.reload();
        registry.reload();                                                  // it fails identically every time

        assertThat(registry.snapshot()).isSameAs(good);
        assertThat(metrics.get("gateway.registry.reload.failures").counter().count())
                .as("every failed reload counts").isEqualTo(2.0);
        assertThat(metrics.get("gateway.registry.reload.stale").gauge().value())
                .as("the data plane is stale and the gauge says so").isEqualTo(1.0);

        when(models.findAllByEnabledTrue()).thenReturn(List.of(dbRow()));    // the row is deleted
        registry.reload();
        assertThat(metrics.get("gateway.registry.reload.stale").gauge().value())
                .as("a successful reload heals the gauge").isEqualTo(0.0);
    }

    /**
     * Review finding 8.7, the reader. A write-time refusal does nothing for a row that already
     * exists, and failing the boot would take a running gateway down over a dishonest rather than
     * dangerous configuration. So the build STRIPS what the adapter cannot honour, warns with what
     * to do about it, and counts: the gates then refuse honestly with no-capable instead of the
     * adapter answering in prose.
     */
    @Test
    void aFeatureTheAdapterCannotHonourIsStrippedOnBuildAndCounted() {
        java.util.UUID anthropicId = java.util.UUID.randomUUID();
        when(providerRepo.findAll()).thenReturn(List.of(
                TestIds.provider(OPENAI_ID, "openai", "openai"),
                TestIds.provider(anthropicId, "anthropic", "anthropic")));
        RegistryModel claude = new RegistryModel(anthropicId, "claude-sonnet-4-5");
        claude.setEnabled(true);
        claude.setCapabilities(java.util.Map.of("features", List.of("tools", "streaming"),
                "input_modalities", List.of("text", "image")));
        when(models.findAllByEnabledTrue()).thenReturn(List.of(dbRow(), claude));
        when(versions.currentVersion()).thenReturn(Optional.of(8L));
        dev.pointsman.gateway.routing.LlmProvider anthropic = mock(dev.pointsman.gateway.routing.LlmProvider.class);
        when(anthropic.name()).thenReturn("anthropic");
        when(anthropic.capabilities()).thenReturn(dev.pointsman.gateway.registry.AdapterCapabilities.textOnly());
        registry.setAdapterCapabilities(AdapterCapabilityDirectory.of(List.of(anthropic)));

        registry.initialLoad();

        CapabilityVector vector = registry.snapshot().entry("claude-sonnet-4-5").capabilityVector();
        assertThat(vector.features()).as("tools stripped, streaming kept")
                .containsExactly(CapabilityVector.Feature.STREAMING);
        assertThat(vector.input()).as("image stripped, text kept")
                .containsExactly(CapabilityVector.Modality.TEXT);
        assertThat(registry.snapshot().entry("gpt-db").capabilityVector().input())
                .as("a row under an unconstrained adapter is believed as written").isNotEmpty();
        assertThat(metrics.get("gateway.registry.capability_stripped").tag("provider", "anthropic")
                .tag("capability", "tools").counter().count()).isEqualTo(1.0);
        assertThat(metrics.get("gateway.registry.capability_stripped").tag("provider", "anthropic")
                .tag("capability", "image").counter().count()).isEqualTo(1.0);
    }

    /** Campaign 71: a declared reasoning_effort survives only on an openai_compatible row with an accepted value; any
     *  other declaration is stripped before the entry (and its quality digest) exists, warned and counted. */
    @Test
    void aReasoningEffortIsKeptOnlyWhereItIsCarriedAndValid() {
        java.util.UUID rowId = java.util.UUID.randomUUID();
        java.util.UUID anthropicId = java.util.UUID.randomUUID();
        when(providerRepo.findAll()).thenReturn(List.of(
                TestIds.provider(OPENAI_ID, "openai", "openai"),
                TestIds.provider(rowId, "openai-row", "openai_compatible"),
                TestIds.provider(anthropicId, "anthropic", "anthropic")));
        RegistryModel low = row(rowId, "gpt-5-mini-low", "low");
        RegistryModel invalid = row(rowId, "gpt-5-mini-bad", "LOW");
        RegistryModel claude = row(anthropicId, "claude-haiku-4-5", "low");
        RegistryModel codeOpenAi = row(OPENAI_ID, "gpt-code", "low");
        RegistryModel none = new RegistryModel(rowId, "gpt-5-mini-default");
        none.setEnabled(true);
        none.setCapabilities(java.util.Map.of("tier", "small"));
        when(models.findAllByEnabledTrue()).thenReturn(List.of(low, invalid, claude, codeOpenAi, none));
        when(versions.currentVersion()).thenReturn(Optional.of(9L));

        registry.initialLoad();

        RegistrySnapshot snap = registry.snapshot();
        assertThat(GenerationControls.reasoningEffort(snap.entry("gpt-5-mini-low"))).isEqualTo("low");
        for (String stripped : List.of("gpt-5-mini-bad", "claude-haiku-4-5", "gpt-code")) {
            assertThat(snap.entry(stripped).capabilities()).as(stripped).doesNotContainKey("reasoning_effort")
                    .containsEntry("tier", "small");
        }
        assertThat(snap.entry("gpt-5-mini-default").capabilities()).isEqualTo(java.util.Map.of("tier", "small"));
        assertThat(GenerationControls.cacheIdentity(snap.entry("gpt-5-mini-default"))).isEmpty();
        assertThat(metrics.get("gateway.registry.capability_stripped").tag("provider", "openai-row")
                .tag("capability", "reasoning_effort").counter().count()).isEqualTo(1.0);
        assertThat(metrics.get("gateway.registry.capability_stripped").tag("provider", "anthropic")
                .tag("capability", "reasoning_effort").counter().count()).isEqualTo(1.0);
        assertThat(metrics.get("gateway.registry.capability_stripped").tag("provider", "openai")
                .tag("capability", "reasoning_effort").counter().count()).isEqualTo(1.0);

        // The quality evidence binds the effort: the registry digest of the same row differs by its value.
        RegistrySnapshot.ModelEntry e = snap.entry("gpt-5-mini-low");
        var high = new java.util.LinkedHashMap<>(e.capabilities());
        high.put("reasoning_effort", "high");
        RegistrySnapshot.ModelEntry asHigh = new RegistrySnapshot.ModelEntry(e.provider(), e.modelId(), e.inputPer1k(),
                e.outputPer1k(), e.contextWindow(), e.maxOutput(), high, e.fallbackModel(), e.deprecatedAt(), e.tags(),
                e.lifecycle(), e.retirementDate(), e.successorModel(), e.family(), null, e.cacheReadPer1k(),
                e.cacheWritePer1k(), e.maxInput(), e.contextOverflow());
        assertThat(dev.pointsman.gateway.quality.policy.RegistryDigests.of(asHigh))
                .isNotEqualTo(dev.pointsman.gateway.quality.policy.RegistryDigests.of(e));
    }

    @Test
    void aThinkingModeSurvivesTheRowAndInvalidReloadKeepsTheLastGoodSnapshot() {
        java.util.UUID kimiId = java.util.UUID.randomUUID();
        when(providerRepo.findAll()).thenReturn(List.of(
                TestIds.provider(kimiId, "kimi", "openai_compatible")));
        RegistryModel kimi = new RegistryModel(kimiId, "kimi-k2.6");
        kimi.setEnabled(true);
        kimi.setCapabilities(Map.of("thinking_mode", "disabled"));
        when(models.findAllByEnabledTrue()).thenReturn(List.of(kimi));
        when(versions.currentVersion()).thenReturn(Optional.of(10L));

        registry.initialLoad();
        RegistrySnapshot good = registry.snapshot();
        assertThat(GenerationControls.thinkingMode(good.entry("kimi-k2.6"))).isEqualTo("disabled");
        assertThat(GenerationControls.cacheIdentity(good.entry("kimi-k2.6")))
                .isEqualTo("thinking_mode=disabled");

        kimi.setCapabilities(Map.of("thinking_mode", "DISABLED"));
        registry.reload();
        assertThat(registry.snapshot()).as("invalid setting cannot silently become provider default").isSameAs(good);

        kimi.setCapabilities(Map.of("thinking_mode", "disabled", "reasoning_effort", "none"));
        registry.reload();
        assertThat(registry.snapshot()).as("contradictory controls cannot replace the serving snapshot").isSameAs(good);
    }

    private static RegistryModel row(java.util.UUID providerId, String modelId, String effort) {
        RegistryModel m = new RegistryModel(providerId, modelId);
        m.setEnabled(true);
        m.setCapabilities(java.util.Map.of("tier", "small", "reasoning_effort", effort));
        return m;
    }

    @Test
    void anAccidentalRegistryWipeKeepsTheLastGoodSnapshot() {
        when(models.findAllByEnabledTrue()).thenReturn(List.of(dbRow()));
        when(versions.currentVersion()).thenReturn(Optional.of(7L));
        registry.initialLoad();
        RegistrySnapshot good = registry.snapshot();

        when(models.findAllByEnabledTrue()).thenReturn(List.of());   // all rows gone
        registry.reload();

        assertThat(registry.snapshot()).isSameAs(good);       // an empty registry must not un-route traffic
    }

    // ── Cold boot: the gateway always serves SOMETHING ────────────────────────

    @Test
    void dbDownAtColdBootSeedsFromYamlThenHealsOnTheFirstGoodReload() {
        when(models.findAllByEnabledTrue()).thenThrow(new RuntimeException("db unreachable"));
        registry.initialLoad();

        RegistrySnapshot seeded = registry.snapshot();
        assertThat(seeded.isSeed()).isTrue();
        assertThat(gauge()).isEqualTo(-1.0);                  // "serving yaml" is a dashboard fact
        assertThat(seeded.entry("gpt-seed").inputPer1k()).isEqualByComparingTo("0.000150");
        assertThat(seeded.resolve("seed-alias")).isEqualTo("gpt-seed");
        assertThat(seeded.providerFallbacks()).containsEntry("anthropic", "claude-haiku-4-5");

        org.mockito.Mockito.reset(models);                    // DB comes back
        when(models.findAllByEnabledTrue()).thenReturn(List.of(dbRow()));
        when(versions.currentVersion()).thenReturn(Optional.of(3L));
        registry.reload();

        assertThat(registry.snapshot().isSeed()).isFalse();   // healed to DB truth
        assertThat(registry.snapshot().version()).isEqualTo(3L);
        assertThat(gauge()).isEqualTo(3.0);
    }

    @Test
    void anEmptyRegistryTableAtColdBootSeedsFromYamlAndStaysSeededWhileEmpty() {
        when(models.findAllByEnabledTrue()).thenReturn(List.of());
        registry.initialLoad();
        assertThat(registry.snapshot().isSeed()).isTrue();

        registry.reload();                                    // still empty → still the seed, no flap
        assertThat(registry.snapshot().isSeed()).isTrue();
        assertThat(gauge()).isEqualTo(-1.0);
    }

    // ── Fixtures ──────────────────────────────────────────────────────────────

    private double gauge() {
        return metrics.get("gateway.registry.version").gauge().value();
    }

    /** One healthy control-plane row: priced, aliased, patterned. */
    private static RegistryModel dbRow() {
        RegistryModel row = new RegistryModel(OPENAI_ID, "gpt-db");
        row.setAliases(List.of("db-alias"));
        row.setInputPer1k(new BigDecimal("0.000150"));
        row.setOutputPer1k(new BigDecimal("0.000600"));
        row.setContextWindow(128_000);
        row.setEnabled(true);
        return row;
    }

    private static RegistrySeed yamlSeed() {
        var catalog = new CatalogProperties(Map.of("gpt-seed",
                new CatalogProperties.ModelMetadata("openai", "gpt", "value",
                        new BigDecimal("0.0002"), List.of("text"), 128_000, List.of(), List.of("seed"))));
        var pricing = new PricingProperties(Map.of("gpt-seed",
                new PricingProperties.ModelRate(new BigDecimal("0.000150"), new BigDecimal("0.000600"))));
        var aliases = new ModelAliasProperties(Map.of("seed-alias", "gpt-seed"));
        var routing = new RoutingProperties(
                List.of(new RoutingProperties.RoutingRule("ollama", List.of("^llama.*"))),
                "openai", Map.of(), null, null, null, false, Map.of());
        var providers = new ProviderProperties("gpt-4o-mini", "claude-haiku-4-5", "llama3.2");
        return new RegistrySeed(catalog, pricing, aliases, routing, providers);
    }
}
