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
 */
public record Requirements(
        Set<CapabilityVector.Modality> inputModalities,
        boolean tools,
        boolean structuredOutput,
        boolean streaming,
        long contextFloor,
        Integer outputFloor) {

    public Requirements {
        inputModalities = inputModalities == null ? Set.of() : Set.copyOf(inputModalities);
    }

    /** A requirements object demanding nothing beyond text (unit-test convenience). */
    public static Requirements none() {
        return new Requirements(Set.of(), false, false, false, 0L, null);
    }
}
