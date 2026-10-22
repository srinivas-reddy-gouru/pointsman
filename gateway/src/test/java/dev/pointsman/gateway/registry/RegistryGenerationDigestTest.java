package dev.pointsman.gateway.registry;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Campaign 75: the registry-wide generation digest's encoding contract (Review 74 F1 residual). */
class RegistryGenerationDigestTest {

    private static RegistrySnapshot.ModelEntry entry(String provider, String id, String effort, String price) {
        Map<String, Object> caps = new LinkedHashMap<>(Map.of("token_encoding", "o200k_base"));
        if (effort != null) {
            caps.put("reasoning_effort", effort);
        }
        return new RegistrySnapshot.ModelEntry(provider, id, new BigDecimal(price), new BigDecimal(price), 128_000, null,
                caps, null, null, List.of());
    }

    private static RegistrySnapshot.ModelEntry thinkingEntry(String provider, String id, String mode) {
        return new RegistrySnapshot.ModelEntry(provider, id, new BigDecimal("1"), new BigDecimal("1"), 128_000,
                null, Map.of("thinking_mode", mode), null, null, List.of());
    }

    private static RegistrySnapshot snap(RegistrySnapshot.ModelEntry... entries) {
        Map<String, RegistrySnapshot.ModelEntry> models = new LinkedHashMap<>();
        for (RegistrySnapshot.ModelEntry e : entries) {
            models.put(e.modelId(), e);
        }
        return new RegistrySnapshot(1L, models, Map.of(), Map.of(), Map.of());
    }

    @Test
    void anOmittedSettingAndAnExplicitNoneAreDifferentConfigurations() {
        String omitted = RegistryGenerationDigest.of(snap(entry("p", "a", null, "1"), entry("p", "f", null, "1")));
        String none = RegistryGenerationDigest.of(snap(entry("p", "a", null, "1"), entry("p", "f", "none", "1")));
        assertThat(none).isNotEqualTo(omitted);
    }

    @Test
    void aFallbackThinkingModeChangesTheRegistryWideGenerationIdentity() {
        String absent = RegistryGenerationDigest.of(snap(entry("p", "primary", null, "1"),
                entry("q", "fallback", null, "1")));
        String disabled = RegistryGenerationDigest.of(snap(entry("p", "primary", null, "1"),
                thinkingEntry("q", "fallback", "disabled")));
        String enabled = RegistryGenerationDigest.of(snap(entry("p", "primary", null, "1"),
                thinkingEntry("q", "fallback", "enabled")));
        assertThat(List.of(absent, disabled, enabled)).doesNotHaveDuplicates();
        assertThat(RegistryGenerationDigest.of(snap(entry("p", "primary", null, "1"),
                entry("q", "fallback", null, "1")))).isEqualTo(absent);
    }

    @Test
    void absentLowHighAbsentReturnsToTheOriginalDigest() {
        String d0 = RegistryGenerationDigest.of(snap(entry("p", "a", null, "1"), entry("p", "f", null, "1")));
        String d1 = RegistryGenerationDigest.of(snap(entry("p", "a", null, "1"), entry("p", "f", "low", "1")));
        String d2 = RegistryGenerationDigest.of(snap(entry("p", "a", null, "1"), entry("p", "f", "high", "1")));
        String d3 = RegistryGenerationDigest.of(snap(entry("p", "a", null, "1"), entry("p", "f", null, "1")));
        assertThat(List.of(d0, d1, d2)).doesNotHaveDuplicates();
        assertThat(d3).as("the same configuration, from a different snapshot object").isEqualTo(d0);
    }

    @Test
    void nonGenerationChangesAndModelOrderDoNotChangeTheDigest() {
        String a = RegistryGenerationDigest.of(snap(entry("p", "a", "low", "1"), entry("q", "b", null, "1")));
        String priceAndOrder = RegistryGenerationDigest.of(snap(entry("q", "b", null, "9"), entry("p", "a", "low", "2")));
        String undeclaredModelAdded = RegistryGenerationDigest.of(snap(entry("p", "a", "low", "1"), entry("q", "b", null, "1"),
                entry("q", "c", null, "1")));
        assertThat(priceAndOrder).isEqualTo(a);
        assertThat(undeclaredModelAdded).as("a model that declares nothing contributes nothing").isEqualTo(a);
    }

    @Test
    void theEncodingIsUnambiguousAcrossFieldBoundaries() {
        String one = RegistryGenerationDigest.of(snap(entry("a", "b,c", "low", "1")));
        String two = RegistryGenerationDigest.of(snap(entry("a,b", "c", "low", "1")));
        String three = RegistryGenerationDigest.of(snap(entry("a\",\"b", "c", "low", "1")));
        // repair 1 (mutant n7): names that COLLIDE when fields are concatenated without a boundary
        String four = RegistryGenerationDigest.of(snap(entry("ab", "c", "low", "1")));
        String five = RegistryGenerationDigest.of(snap(entry("a", "bc", "low", "1")));
        assertThat(List.of(one, two, three, four, five)).doesNotHaveDuplicates();
    }

    @Test
    void anInvalidValueTheReaderWouldStripIsNotAConfiguration() {
        String clean = RegistryGenerationDigest.of(snap(entry("p", "a", null, "1")));
        String invalid = RegistryGenerationDigest.of(snap(entry("p", "a", "LOW", "1")));
        assertThat(invalid).isEqualTo(clean);
    }

    @Test
    void theDigestIsMemoisedPerSnapshotAndNullHasItsOwnNamespace() {
        RegistrySnapshot s = snap(entry("p", "a", "low", "1"));
        assertThat(RegistryGenerationDigest.of(s)).isSameAs(RegistryGenerationDigest.of(s));
        assertThat(RegistryGenerationDigest.of(null)).isEqualTo("no-registry");
        assertThat(GenerationScope.of(s, List.of("a")).identity()).startsWith(GenerationScope.NAMESPACE);
    }
}
