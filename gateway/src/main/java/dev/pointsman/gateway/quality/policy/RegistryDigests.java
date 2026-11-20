package dev.pointsman.gateway.quality.policy;

import dev.pointsman.gateway.quality.EvidenceKeys;
import dev.pointsman.gateway.registry.RegistrySnapshot;

import java.util.Map;
import java.util.TreeMap;

/**
 * A digest of what a registry row says about the MODEL that answers: its provider, the upstream model id, family,
 * windows and declared capabilities. Prices and lifecycle are deliberately excluded - a price change changes cost
 * provenance, not answer quality, and must not silently void quality evidence. Any change to an included field
 * (an alias re-pointed at another upstream model, say) changes the digest, and evidence bound to the old digest
 * stops qualifying until it is re-evaluated.
 */
public final class RegistryDigests {

    public static final String ABSENT = "absent";

    /** Capability-map keys that carry a price, excluded from the digest. */
    static final java.util.Set<String> PRICE_KEYS = java.util.Set.of("cost_per_1k");

    private RegistryDigests() {
    }

    public static String of(RegistrySnapshot.ModelEntry entry) {
        if (entry == null) {
            return ABSENT;
        }
        Map<String, Object> caps = entry.capabilities() == null ? new TreeMap<>() : new TreeMap<>(entry.capabilities());
        // The catalog seed copies a declared price into the capability map (cost_per_1k). It is a price, not a property
        // of the answering model: v1 hashed it, so a repricing voided answer-quality evidence against this class's own
        // contract (found by QualityEvidenceIntegrityTest during the review-07 repair). v2 leaves it out.
        caps.keySet().removeAll(PRICE_KEYS);
        return EvidenceKeys.sha256("registry-digest/v2", String.valueOf(entry.provider()),
                String.valueOf(entry.modelId()), String.valueOf(entry.family()),
                String.valueOf(entry.contextWindow()), String.valueOf(entry.maxOutput()),
                String.valueOf(entry.maxInput()), String.valueOf(caps));
    }
}
