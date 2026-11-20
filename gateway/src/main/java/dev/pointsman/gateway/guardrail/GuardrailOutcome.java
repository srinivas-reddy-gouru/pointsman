package dev.pointsman.gateway.guardrail;

import dev.pointsman.gateway.api.dto.GuardrailResults;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * GR-2: the per-request guardrail outcome accumulator — what the chain DID that the caller could
 * not otherwise see. Explicit and request-owned (the {@code RoutingOutcome.Capture} pattern —
 * created by the controller, threaded through {@code applyInput}/{@code applyOutput}), never a
 * ThreadLocal: the buffer-and-replay streaming path and virtual threads make ambient state fragile.
 *
 * <p>Three channels, matching the {@code X-Guardrail-Result} grammar (Ruling G-A):
 * <ul>
 *   <li><b>flagged</b> — MONITOR rules that would have blocked (or would have redacted): the
 *       existing "flag" outcome, now visible to the caller. Names only.</li>
 *   <li><b>transformed</b> — rules that redacted, with the per-rule count of redacted entities
 *       (Ruling G-B: silent mutation is a lying surface). {@link #UNKNOWN_COUNT} = the rule
 *       redacted but reported no count — disclosed without a number, never as a fabricated one.</li>
 *   <li><b>degraded-open</b> — rules that failed OPEN this request (couldn't run, traffic
 *       proceeded). Fail-closed needs no entry: the 503 {@code guardrail_unavailable} response IS
 *       the disclosure. Only the silent path needs a voice.</li>
 * </ul>
 *
 * <p>Blocks are absent by design — a block is already the loudest possible disclosure (the error
 * envelope). Content-safety is absolute: rule names (the stable lowercase-hyphenated ids,
 * header-safe by construction) and counts only.
 *
 * <p>Not thread-safe by design: one instance per request, mutated only on the request's thread
 * (the single-flight follower shares the leader's RESPONSE, not its outcome — a follower's chain
 * ran its own INPUT stage and skipped OUTPUT compute, and its accumulator says exactly that).
 */
public final class GuardrailOutcome {

    /** A redaction whose entity count is unknown (a {@code Redact} built via the un-counted
     *  factories). Disclosed as the bare rule name — never a fabricated number. */
    public static final int UNKNOWN_COUNT = -1;

    private final Set<String> flagged = new LinkedHashSet<>();
    private final Map<String, Integer> transformed = new LinkedHashMap<>();
    private final Set<String> degradedOpen = new LinkedHashSet<>();

    /** A MONITOR rule would have blocked/redacted. */
    void flag(String rule) {
        flagged.add(rule);
    }

    /** A rule redacted; {@code count} entities ({@link #UNKNOWN_COUNT} = unreported). Repeated
     *  redactions by one rule sum; an unknown count poisons the sum to unknown (never fabricate). */
    void transformed(String rule, int count) {
        transformed.merge(rule, count < 0 ? UNKNOWN_COUNT : count,
                (a, b) -> (a < 0 || b < 0) ? UNKNOWN_COUNT : a + b);
    }

    /** A rule threw and failed OPEN (GR-1's monitor / override path). */
    void degradedOpen(String rule) {
        degradedOpen.add(rule);
    }

    public boolean isEmpty() {
        return flagged.isEmpty() && transformed.isEmpty() && degradedOpen.isEmpty();
    }

    /**
     * The {@code X-Guardrail-Result} value (Ruling G-A grammar), or {@code null} when there is
     * nothing to say — the header must then be ABSENT, not empty (silence = clean).
     */
    public String headerValue() {
        if (isEmpty()) {
            return null;
        }
        List<String> segments = new ArrayList<>(3);
        if (!flagged.isEmpty()) {
            segments.add("flagged=" + String.join(",", flagged));
        }
        if (!transformed.isEmpty()) {
            List<String> parts = new ArrayList<>(transformed.size());
            transformed.forEach((rule, count) ->
                    parts.add(count == null || count < 0 ? rule : rule + ":" + count));
            segments.add("transformed=" + String.join(",", parts));
        }
        if (!degradedOpen.isEmpty()) {
            List<String> parts = new ArrayList<>(degradedOpen.size());
            degradedOpen.forEach(rule -> parts.add(rule + ":open"));
            segments.add("degraded=" + String.join(",", parts));
        }
        return String.join("; ", segments);
    }

    /** The body-extension mirror ({@code guardrail_results}), same content as the header. */
    public GuardrailResults view() {
        Map<String, Integer> t = new LinkedHashMap<>();
        transformed.forEach((rule, count) -> t.put(rule, count != null && count < 0 ? null : count));
        return new GuardrailResults(
                List.copyOf(flagged),
                t,
                degradedOpen.stream().map(r -> new GuardrailResults.Degraded(r, "open")).toList());
    }
}
