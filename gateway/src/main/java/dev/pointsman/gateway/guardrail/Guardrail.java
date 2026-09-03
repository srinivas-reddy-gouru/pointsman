package dev.pointsman.gateway.guardrail;

import java.util.Set;

/**
 * The plug-and-play guardrail contract. <strong>Implement this, annotate {@code @Component}, and it is
 * auto-discovered into the chain — no other file changes</strong> ({@link GuardrailService} collects
 * every {@code Guardrail} bean). A new rule is one new class.
 *
 * <p>Rule-based guardrails (regex/checksum/limits) and the external ones ({@code webhook},
 * {@code openai-moderation}, {@code mistral-moderation}, {@code azure-content-safety}, {@code log},
 * plus Presidio behind {@code pii}) implement this same interface. The external ones call their vendor
 * directly through {@link RestClientTransport} with a timeout; a failure follows the fail posture
 * described on {@link #inspect}. See {@code docs/guardrails.md}.
 */
public interface Guardrail {

    /** Stable id — used in config keys, violation messages, and metric tags. */
    String name();

    /** Which stage(s) this guardrail runs at. */
    Set<Stage> stages();

    /** Inspect the context and decide. Must be side-effect-free. A throw is handled by
     *  {@link GuardrailService}: under ENFORCE it fails <em>closed</em> (503 {@code guardrail_unavailable})
     *  unless the global row sets {@code fail_open_on_error}; under MONITOR it fails <em>open</em> (allow)
     *  and is disclosed as degraded. */
    GuardrailDecision inspect(GuardrailContext ctx);

    /** Chain position (ascending). Cheaper/coarser rules should run first. */
    default int order() {
        return 1000;
    }

    /** UX-4 - this rule's param shapes, DECLARED BESIDE THE READ PATH (override in the same file
     *  that reads the params). Empty means "no editable params declared": the editor renders any
     *  stored values read-only and the validator refuses shape claims it cannot check - the safe
     *  default, never a guessed control. See {@link ParamDescriptor}. */
    default java.util.List<ParamDescriptor> paramDescriptors() {
        return java.util.List.of();
    }

    /** Whether this guardrail is active. Config-driven; see {@link AbstractGuardrail}. */
    default boolean enabled() {
        return true;
    }

    /** {@link GuardrailMode#ENFORCE} (block/redact) or {@link GuardrailMode#MONITOR} (flag only). */
    default GuardrailMode mode() {
        return GuardrailMode.ENFORCE;
    }

    /**
     * Whether this (OUTPUT) guardrail must see the <em>full</em> response before any of it is sent — i.e.
     * it redacts/blocks based on the body and so can't be enforced on a live stream. When any enforcing
     * output guardrail returns true, the controller buffers a {@code stream:true} request and replays it
     * as SSE after guarding (audit A-G3). A metadata-only backstop (e.g. token count) returns false so it
     * doesn't needlessly defeat streaming.
     */
    default boolean requiresBufferedStream() {
        return false;
    }
}
