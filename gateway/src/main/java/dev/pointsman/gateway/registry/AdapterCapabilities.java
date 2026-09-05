package dev.pointsman.gateway.registry;

import java.util.EnumSet;
import java.util.Set;

/**
 * What an ADAPTER can honour, declared by the adapter (review slice 4, finding 8.7).
 *
 * <p>A registry row declares what a model can do; the adapter that carries the call decides what
 * actually reaches the provider. The two disagreed: a {@code claude-*} row declaring
 * {@code features: ["tools"]} cleared both capability gates and the Anthropic adapter, whose mapper
 * discards tool calls and image parts, answered in prose. The gates were honouring a declaration
 * that was false, so the correction is upstream of them: the write door refuses a row that
 * declares what its adapter cannot do, and the registry reader strips it from a row that already
 * exists, counting and warning.
 *
 * <p>The vocabulary lives HERE, on the adapter, and nowhere else. A list typed into the validator
 * would drift from the adapters it describes, which is the shape this program has closed
 * repeatedly; the door and the reader both ask the adapter through {@link AdapterCapabilityDirectory}.
 *
 * <p>{@link #UNCONSTRAINED} means the adapter believes whatever the row declares. It is the
 * default for every provider, and the right answer for the row-parameterized OpenAI-compatible
 * path and the OpenAI adapter, which share the full mapper.
 *
 * @param features        the feature flags this adapter can honour when a row declares them
 * @param inputModalities the input modalities this adapter can carry
 * @param unconstrained   true when the adapter makes no claim and every declaration is believed
 */
public record AdapterCapabilities(Set<CapabilityVector.Feature> features,
                                  Set<CapabilityVector.Modality> inputModalities,
                                  boolean unconstrained) {

    /** Believe the row: the row-backed generic adapter and the OpenAI adapter, which map everything. */
    public static final AdapterCapabilities UNCONSTRAINED =
            new AdapterCapabilities(EnumSet.allOf(CapabilityVector.Feature.class),
                    EnumSet.allOf(CapabilityVector.Modality.class), true);

    /**
     * Text in, text out, streamed or not. {@code STREAMING} and {@code NO_STREAMING} are both
     * honourable because the first is what the adapter does and the second is a restriction a
     * row may declare about itself; every positive feature (tools, JSON mode, structured outputs,
     * reasoning, service tiers, parallel tools) needs mapping the adapter does not have.
     */
    public static AdapterCapabilities textOnly() {
        return new AdapterCapabilities(
                EnumSet.of(CapabilityVector.Feature.STREAMING, CapabilityVector.Feature.NO_STREAMING),
                EnumSet.of(CapabilityVector.Modality.TEXT), false);
    }

    public AdapterCapabilities {
        features = features == null ? Set.of() : Set.copyOf(features);
        inputModalities = inputModalities == null ? Set.of() : Set.copyOf(inputModalities);
    }

    /** The features a row declares that this adapter cannot honour; empty when unconstrained. */
    public Set<CapabilityVector.Feature> undeclarableFeatures(CapabilityVector row) {
        if (unconstrained || row == null) {
            return Set.of();
        }
        EnumSet<CapabilityVector.Feature> out = EnumSet.noneOf(CapabilityVector.Feature.class);
        for (CapabilityVector.Feature f : row.features()) {
            if (!features.contains(f)) {
                out.add(f);
            }
        }
        return out;
    }

    /** The input modalities a row declares that this adapter cannot carry; empty when unconstrained. */
    public Set<CapabilityVector.Modality> undeclarableInputModalities(CapabilityVector row) {
        if (unconstrained || row == null) {
            return Set.of();
        }
        EnumSet<CapabilityVector.Modality> out = EnumSet.noneOf(CapabilityVector.Modality.class);
        for (CapabilityVector.Modality m : row.input()) {
            if (!inputModalities.contains(m)) {
                out.add(m);
            }
        }
        return out;
    }
}
