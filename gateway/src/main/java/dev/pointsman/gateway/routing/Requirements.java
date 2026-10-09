package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.registry.CapabilityVector;

import java.util.Set;

/**
 * requires(r) — what THIS request demands of any model that serves it (REQ-S3-01), extracted from
 * the parsed body before any name matching. The eligible set {@code E(r) =
 * capabilityFilter(A*, requires(r))} is the universe every selection path searches: resolution,
 * tiers, semantic groups, blank-model routing, and every fallback hop (design §2). A text-only
 * model is never a "fallback" for a vision request — it is a guaranteed second failure.
 *
 * <p>{@code inputModalities} never contains TEXT: text is implicit for every chat model (a
 * requirement nothing could fail). {@code tools}/{@code structuredOutput} are fully typed and
 * enforced end-to-end, but the v0.1 wire DTO carries neither {@code tools[]} nor
 * {@code response_format} (tool pass-through is v0.2 — see ROADMAP), so
 * {@link RequirementsExtractor} emits them {@code false} until the DTO grows the fields; the
 * capability machinery lights up without further change when it does.
 *
 * @param inputModalities non-text input modalities present in the body (image parts today)
 * @param tools           {@code tools[]} non-empty (no wire input in v0.1 — always false)
 * @param structuredOutput {@code response_format: json_object|json_schema} (no wire input in v0.1)
 * @param streaming       {@code stream: true}
 * @param contextFloor    estimated prompt tokens (the existing {@code TokenEstimator}, V-12)
 * @param outputFloor     {@code max_tokens} when the caller set one, else null
 * @param countedEncodings exact-tokenizer mode: the token encodings {@code contextFloor} was counted with (the largest
 *                        count over them). EMPTY in estimate mode, where no model's table was used. When non-empty,
 *                        {@link PipelineContext#violation} refuses a dispatch candidate whose declared encoding is not
 *                        one of them: neither its context fit nor its reservation was computed with its table.
 */
public record Requirements(
        Set<CapabilityVector.Modality> inputModalities,
        boolean tools,
        boolean structuredOutput,
        boolean streaming,
        long contextFloor,
        Integer outputFloor,
        Set<String> countedEncodings) {

    public Requirements {
        inputModalities = inputModalities == null ? Set.of() : Set.copyOf(inputModalities);
        countedEncodings = countedEncodings == null ? Set.of() : Set.copyOf(countedEncodings);
    }

    /** Estimate mode (and every pre-tokenizer caller): counted with no model's table. */
    public Requirements(Set<CapabilityVector.Modality> inputModalities, boolean tools, boolean structuredOutput,
                        boolean streaming, long contextFloor, Integer outputFloor) {
        this(inputModalities, tools, structuredOutput, streaming, contextFloor, outputFloor, Set.of());
    }

    /** The same requirements with the prompt counted: {@code contextFloor} under {@code encodings}. */
    public Requirements withCount(long contextFloor, Set<String> encodings) {
        return new Requirements(inputModalities, tools, structuredOutput, streaming, contextFloor, outputFloor, encodings);
    }

    /** A requirements object demanding nothing beyond text (unit-test convenience). */
    public static Requirements none() {
        return new Requirements(Set.of(), false, false, false, 0L, null);
    }
}
