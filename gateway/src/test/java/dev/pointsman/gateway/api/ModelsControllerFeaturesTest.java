package dev.pointsman.gateway.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.dto.ModelInfo;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.identity.EffectiveAllowSetCalculator;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.CandidateResolver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@code GET /v1/models} shows the closed-schema feature claims the registry PARSED for a row -
 * the additive {@code features} array. Before this the listing echoed only the legacy yaml
 * {@code params} key, so a row-authored capability was invisible to the caller discovering
 * models, and the vector model this slice introduces had no way to say what it is.
 *
 * <p>A unit test over the controller, not a context: the fact under test is the projection of a
 * snapshot row into the wire shape, and a snapshot is a value.
 */
class ModelsControllerFeaturesTest {

    private static RegistrySnapshot.ModelEntry model(String id, Map<String, Object> capabilities) {
        return new RegistrySnapshot.ModelEntry("openai", id, null, null, null, null,
                capabilities, null, null, List.of());
    }

    private static ModelsController controller(RegistrySnapshot snapshot) {
        ModelRegistry registry = mock(ModelRegistry.class);
        when(registry.snapshot()).thenReturn(snapshot);
        RoutingProperties routing = new RoutingProperties(List.of(), "openai", Map.of(),
                null, null, null, false, Map.of());
        // No authentication on the thread: the anonymous all-INHERIT chain, A* = the catalog.
        return new ModelsController(registry, new EffectiveAllowSetCalculator(true), routing,
                mock(CandidateResolver.class));
    }

    private static final RegistrySnapshot SNAPSHOT = new RegistrySnapshot(1L, Map.of(
            "text-embedding-3-small", model("text-embedding-3-small",
                    Map.of("features", List.of("embeddings"))),
            "gpt-4o-mini", model("gpt-4o-mini", Map.of("features", List.of("tools", "json_mode"))),
            "bare", model("bare", Map.of())),
            Map.of(), Map.of(), Map.of());

    @Test
    @DisplayName("an embeddings row shows features: [embeddings] on the wire")
    void anEmbeddingsRowShowsItsFeature() throws Exception {
        ModelInfo info = controller(SNAPSHOT).getModel("text-embedding-3-small");

        assertThat(info.features()).containsExactly("embeddings");
        assertThat(new ObjectMapper().writeValueAsString(info))
                .contains("\"features\":[\"embeddings\"]");
    }

    @Test
    @DisplayName("a chat row shows its own parsed claims, sorted, and never the embeddings one")
    void aChatRowShowsItsOwnClaims() {
        ModelInfo info = controller(SNAPSHOT).getModel("gpt-4o-mini");

        assertThat(info.features()).containsExactly("json_mode", "tools");
    }

    @Test
    @DisplayName("a row claiming nothing omits the field - the pre-slice wire shape, byte for byte")
    void aBareRowOmitsTheField() throws Exception {
        ModelInfo info = controller(SNAPSHOT).getModel("bare");

        assertThat(info.features()).isNull();
        assertThat(new ObjectMapper().writeValueAsString(info)).doesNotContain("features");
    }

    @Test
    @DisplayName("the listing carries the same projection per row")
    void theListingCarriesFeatures() {
        List<ModelInfo> data = controller(SNAPSHOT).listModels().data();

        assertThat(data).filteredOn(m -> m.id().equals("text-embedding-3-small"))
                .singleElement()
                .extracting(ModelInfo::features)
                .isEqualTo(List.of("embeddings"));
    }
}
