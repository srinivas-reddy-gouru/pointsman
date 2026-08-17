package dev.pointsman.gateway.registry;

import dev.pointsman.gateway.config.CatalogProperties;
import dev.pointsman.gateway.routing.Requirements;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * THE ASSERTION COMMIT 7 DEPENDS ON: a model declared in the yaml catalog with
 * {@code params: [tools]} must produce a vector that SATISFIES a tools requirement.
 *
 * <p>Before this, it did not. {@code RegistrySeed.capabilitiesOf} writes the catalog's
 * {@code params} list into the capabilities map, and {@code CapabilityVector.parse} never read
 * that key - not as a feature list, not as a legacy form. The seed also never emits
 * {@code features}. So a yaml-seeded deployment could not declare {@code TOOLS} by any means
 * available to it, and the moment {@code RequirementsExtractor} stops hardcoding {@code false}
 * for tools, {@code CapabilityFilter} would drop every yaml-seeded model and E(r) would empty.
 *
 * <p>The test deliberately goes through the SEED's own writer rather than hand-building the map:
 * what needs pinning is that the thing the seed actually writes is the thing the parser actually
 * reads. A hand-built map would pin the parser against a fixture and let the two drift.
 */
class SeedCapabilityDeclarationTest {

    private static final Requirements TOOLS_REQUEST = new Requirements(
            Set.of(CapabilityVector.Modality.TEXT), true, false, false, 0L, null);

    /** Parses whatever the seed would write for this catalog entry - seed writer included. */
    private static CapabilityVector seeded(List<String> params, List<String> modality) {
        CatalogProperties.ModelMetadata meta = new CatalogProperties.ModelMetadata(
                "openai", "gpt-4o", "balanced", new BigDecimal("0.001"), modality, 128000,
                params, List.of());
        Map<String, Object> capabilities = RegistrySeed.capabilitiesOfForTest(meta);
        // The seed OMITS the key entirely for an empty list (capabilitiesOf guards on isEmpty),
        // so the drift guard only applies when there is something to write. It caught this
        // itself on first run, which is the behaviour worth keeping.
        if (!params.isEmpty()) {
            assertThat(capabilities)
                    .as("the seed must actually write the key the parser reads - if this fails, "
                            + "the two halves have drifted and the pin below proves nothing")
                    .containsKey("params");
        }
        return CapabilityVector.parse(capabilities, 128000, 4096);
    }

    @Test
    @DisplayName("params: [tools] satisfies a tools requirement - the T-1 assertion")
    void seededToolsParamSatisfiesAToolsRequirement() {
        CapabilityVector vector = seeded(List.of("tools"), List.of("text"));
        assertThat(vector.features()).contains(CapabilityVector.Feature.TOOLS);
        assertThat(vector.satisfies(TOOLS_REQUEST))
                .as("a yaml-seeded model that declares tools must survive CapabilityFilter once "
                        + "the extractor reads tools off the wire")
                .isTrue();
    }

    @Test
    @DisplayName("a model that declares no params still refuses a tools request - conservatism intact")
    void seededWithoutToolsStillRefuses() {
        CapabilityVector vector = seeded(List.of(), List.of("text"));
        assertThat(vector.features()).doesNotContain(CapabilityVector.Feature.TOOLS);
        assertThat(vector.satisfies(TOOLS_REQUEST))
                .as("a capability not claimed is a capability not had - TOOLS is not one of the "
                        + "two documented exceptions, and this fix must not have widened that")
                .isFalse();
    }

    @Test
    @DisplayName("the sibling keeps working: params and modality are read from the same seed map")
    void paramsDoNotDisturbTheModalitySibling() {
        CapabilityVector vector = seeded(List.of("tools", "json"), List.of("text", "image"));
        assertThat(vector.features())
                .contains(CapabilityVector.Feature.TOOLS, CapabilityVector.Feature.JSON_MODE);
        assertThat(vector.input())
                .as("the modality list is parsed from the same map and must be unaffected")
                .contains(CapabilityVector.Modality.IMAGE);
    }

    @Test
    @DisplayName("an unknown param is inert, not fatal - it must not cost the model its other claims")
    void unknownParamIsInert() {
        CapabilityVector vector = seeded(List.of("tools", "wormhole"), List.of("text", "image"));
        assertThat(vector.features()).contains(CapabilityVector.Feature.TOOLS);
        assertThat(vector.input())
                .as("read-path tolerance: a typo in one list entry must not collapse the vector "
                        + "to NONE and silently strip an unrelated capability")
                .contains(CapabilityVector.Modality.IMAGE);
    }
}
