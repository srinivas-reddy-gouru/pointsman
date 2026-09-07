package dev.pointsman.gateway.registry;

import dev.pointsman.gateway.config.CatalogProperties;
import dev.pointsman.gateway.config.ModelAliasProperties;
import dev.pointsman.gateway.config.ProviderProperties;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.registry.admin.RegistryModel;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.registry.admin.RegistryVersionRepository;
import dev.pointsman.gateway.registry.admin.TestIds;
import dev.pointsman.gateway.routing.Requirements;
import dev.pointsman.gateway.tenancy.PricingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The two guard points for a half-declared embeddings row, one per door the admin validation
 * never sees. The yaml seed FAILS THE BOOT, because its author wrote the file and can fix it. A
 * stored row is loaded with its chat claims STRIPPED, warned about and counted, because refusing
 * a row that is already there would take the whole snapshot down; the strip makes the exclusion
 * win, so the row can only ever serve embeddings. A clean embeddings row passes both untouched.
 */
class EmbeddingsRowGuardTest {

    private static final UUID OPENAI_ID = UUID.randomUUID();

    // ── the seed: refuse the boot ────────────────────────────────────────────────

    private static RegistrySeed seedWith(String modelId, List<String> params, List<String> modality) {
        var catalog = new CatalogProperties(Map.of(modelId,
                new CatalogProperties.ModelMetadata("openai", null, null, null, modality, 8191, params, List.of())));
        var routing = new RoutingProperties(List.of(), "openai", Map.of(), null, null, null, false, Map.of());
        return new RegistrySeed(catalog, new PricingProperties(Map.of()), new ModelAliasProperties(Map.of()),
                routing, new ProviderProperties(null, null, null));
    }

    @Test
    @DisplayName("a yaml row declaring embeddings beside a chat claim fails the boot, naming the model and both sides")
    void aHalfDeclaredYamlRowFailsBoot() {
        assertThatThrownBy(() -> seedWith("text-embedding-3-small", List.of("embeddings", "tools"), List.of("text")).build())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("text-embedding-3-small")
                .hasMessageContaining("embeddings")
                .hasMessageContaining("tools");
        assertThatThrownBy(() -> seedWith("text-embedding-3-small", List.of("embeddings"), List.of("text", "image")).build())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("image_input");
    }

    @Test
    @DisplayName("a clean embeddings yaml row seeds untouched")
    void aCleanEmbeddingsYamlRowSeeds() {
        RegistrySnapshot snapshot = seedWith("text-embedding-3-small", List.of("embeddings"), List.of("text")).build();

        CapabilityVector vector = snapshot.entry("text-embedding-3-small").capabilityVector();
        assertThat(vector.features()).containsExactly(CapabilityVector.Feature.EMBEDDINGS);
        assertThat(vector.satisfies(Requirements.embeddings(10))).isTrue();
        assertThat(vector.satisfies(Requirements.none())).isFalse();
    }

    // ── the stored row: strip, warn, count ─────────────────────────────────────

    private record Wired(ModelRegistry registry, SimpleMeterRegistry metrics) { }

    private static Wired registryWith(RegistryModel... rows) {
        RegistryModelRepository models = mock(RegistryModelRepository.class);
        RegistryProviderRepository providerRepo = mock(RegistryProviderRepository.class);
        RegistryVersionRepository versions = mock(RegistryVersionRepository.class);
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        when(providerRepo.findAll()).thenReturn(List.of(TestIds.provider(OPENAI_ID, "openai", "openai")));
        when(models.findAllByEnabledTrue()).thenReturn(List.of(rows));
        when(versions.currentVersion()).thenReturn(Optional.of(9L));
        ModelRegistry registry = new ModelRegistry(models, providerRepo, versions,
                seedWith("gpt-seed", List.of(), List.of("text")), metrics);
        registry.initialLoad();
        return new Wired(registry, metrics);
    }

    private static RegistryModel row(String modelId, Map<String, Object> capabilities) {
        RegistryModel row = new RegistryModel(OPENAI_ID, modelId);
        row.setInputPer1k(new BigDecimal("0.00002"));
        row.setOutputPer1k(BigDecimal.ZERO);
        row.setEnabled(true);
        row.setCapabilities(capabilities);
        return row;
    }

    @Test
    @DisplayName("a stored row declaring embeddings beside chat claims loads STRIPPED to embeddings only, counted on the drift meter")
    void aHalfDeclaredStoredRowLoadsStripped() {
        Wired wired = registryWith(row("text-embedding-3-small", Map.of(
                "features", List.of("embeddings", "tools", "json_mode"),
                "input_modalities", List.of("text", "image"))));

        CapabilityVector vector = wired.registry().snapshot().entry("text-embedding-3-small").capabilityVector();
        assertThat(vector.features())
                .as("the chat claims are gone; the exclusion wins")
                .containsExactly(CapabilityVector.Feature.EMBEDDINGS);
        assertThat(vector.input()).containsExactly(CapabilityVector.Modality.TEXT);
        assertThat(vector.satisfies(Requirements.none()))
                .as("thereafter it fails a chat requirement - mutation: remove the strip and this reddens")
                .isFalse();
        assertThat(vector.satisfies(Requirements.embeddings(10))).isTrue();
        assertThat(wired.metrics().get("gateway.registry.capability_parse_failures").counter().count())
                .as("counted where an unparseable row is counted")
                .isEqualTo(1.0);
        assertThat(wired.registry().snapshot().version()).as("the snapshot still swapped: no row takes it down").isEqualTo(9L);
    }

    @Test
    @DisplayName("a clean stored embeddings row is untouched by the reader and not counted")
    void aCleanStoredEmbeddingsRowIsUntouched() {
        Wired wired = registryWith(
                row("text-embedding-3-small", Map.of("features", List.of("embeddings"))),
                row("gpt-4o-mini", Map.of("features", List.of("tools"), "input_modalities", List.of("text", "image"))));

        assertThat(wired.registry().snapshot().entry("text-embedding-3-small").capabilityVector().features())
                .containsExactly(CapabilityVector.Feature.EMBEDDINGS);
        assertThat(wired.registry().snapshot().entry("gpt-4o-mini").capabilityVector().features())
                .as("a chat row is not the guard's business").containsExactly(CapabilityVector.Feature.TOOLS);
        assertThat(wired.metrics().get("gateway.registry.capability_parse_failures").counter().count()).isZero();
    }
}
