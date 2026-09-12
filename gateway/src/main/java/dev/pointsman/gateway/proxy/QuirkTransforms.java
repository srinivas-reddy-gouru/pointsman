package dev.pointsman.gateway.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.registry.QuirkSet;
import org.springframework.ai.chat.model.Generation;

import java.util.ArrayList;
import java.util.List;

/**
 * The six quirks as SMALL, INDEPENDENT transforms — each a pure function, each tested in isolation,
 * composed by the generic adapter. None of them knows a vendor's name; each transforms the request
 * (or reads the response) per a flag on the providers row. That independence is the whole design:
 * a new vendor combines existing flags, it does not add branches.
 *
 * <p>Layer per quirk (chosen by what Spring AI 1.1 expresses, verified against the 1.1.0 jars):
 * <ul>
 *   <li>{@code temperatureClamp}, {@code systemRole:prepend_user} — DTO-level pre-transforms;</li>
 *   <li>{@code maxTokensField}, {@code streamUsage} — {@code OpenAiChatOptions} (Spring AI has
 *       first-class {@code maxCompletionTokens} and {@code streamOptions});</li>
 *   <li>{@code systemRole:developer} — WIRE-level request rewrite ({@link #renameSystemRolesTo}):
 *       Spring AI's Role enum has no DEVELOPER and hardcodes SystemMessage → "system", so the only
 *       place the rename can happen is the outbound JSON body;</li>
 *   <li>{@code reasoningField} — response-side read ({@link #reasoningOf}): Spring AI parses
 *       {@code reasoning_content} into the generation output's metadata on BOTH the sync and
 *       streaming paths (shared {@code buildGeneration}, verified in the 1.1.0 bytecode);</li>
 *   <li>{@code errorGrammar} — not a transform: strategy selection in the adapter.</li>
 * </ul>
 */
final class QuirkTransforms {

    /** The metadata key {@code OpenAiChatModel.buildGeneration} files reasoning under (1.1.0). */
    static final String REASONING_METADATA_KEY = "reasoningContent";

    private QuirkTransforms() { }

    // ── temperatureClamp ──────────────────────────────────────────────────────

    /**
     * Clamps into [min, max]. A null temperature normally stays null (the provider's own
     * default applies) - EXCEPT under a single-valued clamp (min == max), which applies to an
     * absent temperature too. THE RULING (Test A, Finding 1): a single-valued range is a
     * statement about the MODEL - it accepts exactly one value - not about the caller's
     * input. Without this, "null stays null" was a broken promise anyway: Spring AI's
     * model-builder default options carry temperature 0.7 (1.1.0 bytecode, never overridden
     * by the cache), so the wire saw 0.7 AFTER the clamp had passed null - Kimi's [1.0, 1.0]
     * refused every temperature-less request while the probe, sending an explicit value the
     * clamp could fix, kept passing. The broader 0.7 injection stands as a filed finding; a
     * range clamp still passes absence through.
     */
    static Double clampTemperature(Double temperature, QuirkSet.TemperatureClamp clamp) {
        if (clamp == null) {
            return temperature;
        }
        if (temperature == null) {
            return clamp.min() == clamp.max() ? clamp.min() : null;
        }
        return Math.min(clamp.max(), Math.max(clamp.min(), temperature));
    }

    // ── systemRole: prepend_user ──────────────────────────────────────────────

    /**
     * For providers with NO system-message support: folds every instruction-class message's text
     * ({@code system} and, since G07, {@code developer}) into the first user message
     * ({@code "<system>\n\n<user>"}), preserving order among the rest. If no user message exists,
     * the system text becomes one. The first user message keeps every other component
     * ({@code withContent}): a text-plus-image first turn keeps its image.
     */
    /** The instruction class: what the adapters map to the system message (G07). */
    private static boolean isInstruction(ChatMessage m) {
        return "system".equals(m.role()) || "developer".equals(m.role());
    }

    static List<ChatMessage> foldSystemIntoFirstUser(List<ChatMessage> messages) {
        List<String> systemTexts = messages.stream()
                .filter(QuirkTransforms::isInstruction)
                .map(ChatMessage::content)
                .filter(c -> c != null && !c.isBlank())
                .toList();
        if (systemTexts.isEmpty()) {
            return messages;
        }
        String preamble = String.join("\n\n", systemTexts);
        List<ChatMessage> folded = new ArrayList<>();
        boolean prepended = false;
        for (ChatMessage m : messages) {
            if (isInstruction(m)) {
                continue;                                   // absorbed into the preamble
            }
            if (!prepended && "user".equals(m.role())) {
                folded.add(m.withContent(preamble + "\n\n" + nullToEmpty(m.content())));   // G08
                prepended = true;
            } else {
                folded.add(m);
            }
        }
        if (!prepended) {
            folded.add(0, new ChatMessage("user", preamble));
        }
        return folded;
    }

    // ── systemRole: developer (wire-level) ────────────────────────────────────

    /**
     * Rewrites {@code "role":"system"} → {@code "role":"developer"} in an outbound
     * chat-completions JSON body. Touches ONLY {@code messages[*].role}; every other byte of the
     * request passes through untouched (the #28146 discipline: request-shaping code transforms the
     * provider contract, it never introduces fields).
     */
    static byte[] renameSystemRolesTo(byte[] jsonBody, String targetRole, ObjectMapper mapper) {
        try {
            JsonNode root = mapper.readTree(jsonBody);
            JsonNode messages = root.path("messages");
            boolean changed = false;
            if (messages.isArray()) {
                for (JsonNode message : messages) {
                    if (message instanceof ObjectNode obj && "system".equals(obj.path("role").asText())) {
                        obj.put("role", targetRole);
                        changed = true;
                    }
                }
            }
            return changed ? mapper.writeValueAsBytes(root) : jsonBody;
        } catch (Exception e) {
            // A body we cannot parse we must not rewrite — forward the original rather than
            // corrupt it. (Cannot happen for bodies Spring AI serialized; belt-and-braces.)
            return jsonBody;
        }
    }

    // ── reasoningField (response side) ────────────────────────────────────────

    /**
     * The provider's {@code reasoning_content} for one generation, or null. Works for sync
     * responses and streaming deltas alike — Spring AI's shared {@code buildGeneration} files the
     * field under the same metadata key on both paths.
     */
    static String reasoningOf(Generation generation) {
        if (generation == null || generation.getOutput() == null
                || generation.getOutput().getMetadata() == null) {
            return null;
        }
        Object reasoning = generation.getOutput().getMetadata().get(REASONING_METADATA_KEY);
        return reasoning instanceof String s && !s.isEmpty() ? s : null;
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}
