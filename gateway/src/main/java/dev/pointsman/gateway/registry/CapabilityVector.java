package dev.pointsman.gateway.registry;

import dev.pointsman.gateway.routing.Requirements;

import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The typed, parsed form of a model row's {@code capabilities} JSONB â parsed ONCE at snapshot
 * build, exposing the SINGLE {@link #satisfies(Requirements)} every consumer calls:
 * {@code CapabilityFilter}, resolution, and Gate 2 (REQ-REG-02 â one implementation; the LiteLLM
 * #9297/#11370 "flags configured but ignored by the plumbing" class killed at the type level).
 *
 * <h2>The closed schema (version 1)</h2>
 * Admin writes accept ONLY: {@code input_modalities} / {@code output_modalities} (arrays over
 * {@link Modality}) and {@code features} (array over {@link Feature}); unknown keys are 400s
 * naming the key. Parsing existing rows additionally maps the LEGACY sparse booleans
 * ({@code visionâimage input}, {@code toolsâTOOLS}, {@code json_modeâJSON_MODE}) â the D-REG-3
 * backfill applied at parse time, so old rows keep working while new writes are strict.
 *
 * <h2>Absent-claim semantics (D-REG-3, ruled conservative â with two reasoned exceptions)</h2>
 * A capability not claimed is a capability not had: a false negative excludes a model from E(r)
 * (safe); a false positive sends an image to a text model (the bug). Two documented exceptions
 * where blanket-conservative would 400 every request against pre-V11 sparse rows:
 * <ul>
 *   <li><b>TEXT is implicit</b> â every chat model serves text; requirements never demand it.</li>
 *   <li><b>STREAMING absent = capable</b> â streaming here is a GATEWAY transport property (all
 *       three adapters stream any model over SSE), not a per-model claim; a model that genuinely
 *       cannot stream declares {@code features: ["no_streaming"]} explicitly.</li>
 * </ul>
 * Context/output floors check only against DECLARED windows (a null {@code context_window} makes
 * no claim to validate against; a genuine overflow surfaces as the provider's typed error).
 *
 * <h2>Embeddings rows are exclusive (the one two-way claim)</h2>
 * {@link Feature#EMBEDDINGS} is the exception to absent-means-not-had running one way only: a
 * request that requires embeddings is satisfied only by a row claiming it, AND a chat request is
 * never satisfied by such a row. Text being implicit is exactly why - a vector model claims
 * nothing else, so without the exclusion it would be eligible for every text chat request.
 * {@link #missing} names the direction ({@code embeddings} or {@code chat}).
 */
public record CapabilityVector(
        Set<Modality> input,
        Set<Modality> output,
        Set<Feature> features,
        Integer maxInput,
        Integer maxOutput) {

    /** Input/output modalities of the closed schema. TEXT exists for completeness of authoring;
     *  requirements never demand it (implicit). */
    public enum Modality { TEXT, IMAGE, AUDIO, PDF }

    /** Feature flags of the closed schema. {@code NO_STREAMING} is the explicit ABSENCE claim
     *  (see class javadoc â streaming defaults capable). */
    public enum Feature {
        TOOLS, PARALLEL_TOOLS, JSON_MODE, STRUCTURED_OUTPUTS, REASONING, STREAMING, NO_STREAMING,
        // Slice ② (REQ-S9-08): the model supports OpenAI service_tier passthrough. A PASSTHROUGH
        // capability only — never extracted into Requirements, never a routing input.
        SERVICE_TIERS,
        /**
         * The model produces vectors, not chat. Exclusive in BOTH directions ({@link #satisfies}):
         * a request that requires embeddings resolves only to a row claiming this, and a chat
         * request never resolves to one. Needed because text is implicit - without this flag a
         * plain embeddings row would satisfy every text chat request and be routed to as chat.
         * The write path keeps the claim whole: it refuses this beside any chat capability
         * ({@link #embeddingsConflicts}).
         */
        EMBEDDINGS
    }

    /** The fail-safe vector of an unparseable row: claims nothing, satisfies only bare-text
     *  requestsâ¦ and is excluded from E(r) the moment a request requires anything (G-8). */
    public static final CapabilityVector NONE =
            new CapabilityVector(Set.of(), Set.of(), Set.of(), null, null);

    public CapabilityVector {
        input = input == null ? Set.of() : Set.copyOf(input);
        output = output == null ? Set.of() : Set.copyOf(output);
        features = features == null ? Set.of() : Set.copyOf(features);
    }

    /** This vector without the given features and input modalities (8.7: what the adapter cannot
     *  honour is stripped from a row's declaration before the gates read it). */
    public CapabilityVector without(Set<Feature> droppedFeatures, Set<Modality> droppedInput) {
        java.util.EnumSet<Feature> f = features.isEmpty() ? java.util.EnumSet.noneOf(Feature.class)
                : java.util.EnumSet.copyOf(features);
        f.removeAll(droppedFeatures);
        java.util.EnumSet<Modality> in = input.isEmpty() ? java.util.EnumSet.noneOf(Modality.class)
                : java.util.EnumSet.copyOf(input);
        in.removeAll(droppedInput);
        return new CapabilityVector(in, output, f, maxInput, maxOutput);
    }

    /** THE capability check â the one implementation resolution, CapabilityFilter, and Gate 2 call. */
    public boolean satisfies(Requirements r) {
        // Embeddings are exclusive both ways: an embeddings request needs the claim, and a chat
        // request must never land on a vector model - which would pass every other check below,
        // since text is implicit and such a row claims nothing else.
        if (r.embeddings() != features.contains(Feature.EMBEDDINGS)) {
            return false;
        }
        for (Modality m : r.inputModalities()) {
            if (m != Modality.TEXT && !input.contains(m)) {
                return false;
            }
        }
        if (r.tools() && !features.contains(Feature.TOOLS)) {
            return false;
        }
        if (r.structuredOutput()
                && !features.contains(Feature.JSON_MODE)
                && !features.contains(Feature.STRUCTURED_OUTPUTS)) {
            return false;
        }
        if (r.streaming() && features.contains(Feature.NO_STREAMING)) {
            return false;
        }
        if (maxInput != null && r.contextFloor() > maxInput) {
            return false;
        }
        return maxOutput == null || r.outputFloor() == null || r.outputFloor() <= maxOutput;
    }

    /** The requirement dimensions this vector fails â feeds {@code X-Missing-Capability}. */
    public List<String> missing(Requirements r) {
        List<String> gaps = new java.util.ArrayList<>();
        // The direction is named: "embeddings" when a chat model met a vector request, "chat"
        // when a vector model met a chat request - so the NoCapable message says which way.
        if (r.embeddings() && !features.contains(Feature.EMBEDDINGS)) {
            gaps.add("embeddings");
        } else if (!r.embeddings() && features.contains(Feature.EMBEDDINGS)) {
            gaps.add("chat");
        }
        for (Modality m : r.inputModalities()) {
            if (m != Modality.TEXT && !input.contains(m)) {
                gaps.add(m.name().toLowerCase(Locale.ROOT) + "_input");
            }
        }
        if (r.tools() && !features.contains(Feature.TOOLS)) {
            gaps.add("tools");
        }
        if (r.structuredOutput() && !features.contains(Feature.JSON_MODE)
                && !features.contains(Feature.STRUCTURED_OUTPUTS)) {
            gaps.add("structured_output");
        }
        if (r.streaming() && features.contains(Feature.NO_STREAMING)) {
            gaps.add("streaming");
        }
        if (maxInput != null && r.contextFloor() > maxInput) {
            gaps.add("context_window");
        }
        if (maxOutput != null && r.outputFloor() != null && r.outputFloor() > maxOutput) {
            gaps.add("max_output");
        }
        return gaps;
    }

    // ââ parsing (snapshot build; strict-key validation lives in RegistryAdminService) âââââââââ

    /**
     * The claims that cannot stand beside {@code EMBEDDINGS}: every other feature and every
     * non-text modality. A vector model has no tools, no JSON mode, no streaming claim and no
     * vision; a row declaring both is half-declared, and the write path refuses it naming these.
     * Empty when the row is not an embeddings row, or when it is one and claims nothing else.
     * Enum order, so the message is stable.
     */
    public List<String> embeddingsConflicts() {
        if (!features.contains(Feature.EMBEDDINGS)) {
            return List.of();
        }
        List<String> conflicts = new java.util.ArrayList<>();
        for (Feature f : Feature.values()) {
            if (f != Feature.EMBEDDINGS && features.contains(f)) {
                conflicts.add(f.name().toLowerCase(Locale.ROOT));
            }
        }
        for (Modality m : Modality.values()) {
            if (m != Modality.TEXT && input.contains(m)) {
                conflicts.add(m.name().toLowerCase(Locale.ROOT) + "_input");
            }
        }
        for (Modality m : Modality.values()) {
            if (m != Modality.TEXT && output.contains(m)) {
                conflicts.add(m.name().toLowerCase(Locale.ROOT) + "_output");
            }
        }
        return List.copyOf(conflicts);
    }

    /**
     * The whole-claim shape of an embeddings row: text in, text out, {@code EMBEDDINGS} alone,
     * the declared windows kept. What the registry reader loads for a stored row that declared
     * chat claims beside the embeddings one - the exclusion wins, so the row can only ever serve
     * embeddings (the safe direction; the dangerous one is a vector model answering chat).
     */
    public CapabilityVector embeddingsOnly() {
        return new CapabilityVector(Set.of(Modality.TEXT), Set.of(Modality.TEXT),
                Set.of(Feature.EMBEDDINGS), maxInput, maxOutput);
    }

    /** The closed key set for admin-write validation (REQ-REG-02), schema version 1. */
    public static final Set<String> SCHEMA_V1_KEYS =
            Set.of("input_modalities", "output_modalities", "features");

    /**
     * Parses a row's JSONB into the typed vector. Legacy sparse booleans are mapped (the parse-time
     * D-REG-3 backfill); unknown keys/values here are IGNORED (read path is tolerant â strictness
     * belongs to the write path). Throws only on structurally hopeless input; callers convert that
     * to {@link #NONE} + WARN + drift event (never boot-blocking).
     */
    public static CapabilityVector parse(Map<String, Object> json, Integer contextWindow, Integer maxOutput) {
        EnumSet<Modality> in = EnumSet.of(Modality.TEXT);
        EnumSet<Modality> out = EnumSet.of(Modality.TEXT);
        EnumSet<Feature> feats = EnumSet.noneOf(Feature.class);
        if (json != null) {
            addEnums(in, json.get("input_modalities"), Modality.class);
            addEnums(out, json.get("output_modalities"), Modality.class);
            addEnums(feats, json.get("features"), Feature.class);
            // Legacy sparse booleans (pre-V11 rows): {"vision": true, "tools": false, ...}
            if (Boolean.TRUE.equals(json.get("vision"))) {
                in.add(Modality.IMAGE);
            }
            if (Boolean.TRUE.equals(json.get("tools"))) {
                feats.add(Feature.TOOLS);
            }
            if (Boolean.TRUE.equals(json.get("json_mode"))) {
                feats.add(Feature.JSON_MODE);
            }
            // Legacy catalog list (the yaml seed rides ModelMetadata through capabilities):
            // modality: [text, image|vision, audio] â input modalities.
            // params: [tools, json] -> features. THE SIBLING of the modality list below, and
            // the reason T-1 exists: RegistrySeed.capabilitiesOf writes this key for every
            // yaml-catalogued model, and until this block existed NOTHING READ IT - so a
            // yaml-seeded deployment could not declare TOOLS by any means available to it, and
            // an extractor reading tools off the wire would empty E(r) for every tools request
            // against one. Read-path tolerance matches the sibling exactly: an unknown value is
            // inert here, because strictness belongs to the write path and a throw would collapse
            // the WHOLE vector to NONE - one typo would cost a model its vision claim too.
            if (json.get("params") instanceof List<?> params) {
                for (Object item : params) {
                    if (item instanceof String s) {
                        switch (s.trim().toLowerCase(Locale.ROOT)) {
                            case "tools", "function_calling" -> feats.add(Feature.TOOLS);
                            case "json", "json_mode" -> feats.add(Feature.JSON_MODE);
                            case "structured_outputs" -> feats.add(Feature.STRUCTURED_OUTPUTS);
                            // The seed's way to declare a vector model (the T-1 lesson: a claim
                            // the yaml cannot make is a claim no seeded deployment can make).
                            case "embeddings" -> feats.add(Feature.EMBEDDINGS);
                            default -> { }   // unknown values inert on read, as for modality
                        }
                    }
                }
            }
            if (json.get("modality") instanceof List<?> modality) {
                for (Object item : modality) {
                    if (item instanceof String s) {
                        switch (s.trim().toLowerCase(Locale.ROOT)) {
                            case "image", "vision" -> in.add(Modality.IMAGE);
                            case "audio" -> in.add(Modality.AUDIO);
                            case "pdf", "document" -> in.add(Modality.PDF);
                            default -> { }   // "text" implicit; unknown values inert on read
                        }
                    }
                }
            }
        }
        return new CapabilityVector(Collections.unmodifiableSet(in), Collections.unmodifiableSet(out),
                Collections.unmodifiableSet(feats), contextWindow, maxOutput);
    }

    private static <E extends Enum<E>> void addEnums(EnumSet<E> target, Object raw, Class<E> type) {
        if (!(raw instanceof List<?> list)) {
            return;
        }
        for (Object item : list) {
            if (item instanceof String s) {
                try {
                    target.add(Enum.valueOf(type, s.trim().toUpperCase(Locale.ROOT)));
                } catch (IllegalArgumentException unknownValue) {
                    // Read path tolerant: an unknown value contributes nothing (write path rejects).
                }
            }
        }
    }
}
