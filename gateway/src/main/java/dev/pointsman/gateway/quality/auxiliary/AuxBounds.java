package dev.pointsman.gateway.quality.auxiliary;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.registry.RegistrySnapshot;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;

/**
 * THE conservative cost bound of one auxiliary attempt (review 07, R2), computed from the EFFECTIVE outbound request -
 * the one that is serialized and sent - and the row's prices. The ledger reserves exactly this amount, atomically, and
 * keeps it as unknown liability if the outcome is never observed. Every auxiliary caller (judge, alternative answer,
 * cascade escalation) goes through here; there is no fixed per-attempt reservation any more.
 *
 * <p>Upper bound, not estimate:
 * <ul>
 *   <li>prompt tokens are bounded by UTF-8 BYTES of everything the provider tokenizes (message text, tool calls, tool
 *       definitions) plus a per-message framing allowance: a byte-level tokenizer never emits more tokens than bytes;</li>
 *   <li>completion tokens are bounded by the request's own cap times {@code n} - so the caller must SET the cap on the
 *       outbound request ({@link #withEnforcedCap}); a request without one cannot be bounded;</li>
 *   <li>anything this does not price - image parts, audio, an unpriced row - makes the attempt UNBOUNDED, and an
 *       unbounded attempt is refused before dispatch rather than admitted on a guess.</li>
 * </ul>
 */
public final class AuxBounds {

    /** Framing allowance per message (role tokens, separators), and per request. Deliberately generous. */
    static final long PER_MESSAGE = 16;
    static final long PER_REQUEST = 32;

    private static final ObjectMapper JSON = new ObjectMapper();

    private AuxBounds() {
    }

    /**
     * The outbound request with its output cap made explicit: the caller's own cap when it set one, else the row's
     * maximum output; null when neither exists (unbounded - refuse before dispatch).
     */
    public static ChatCompletionRequest withEnforcedCap(ChatCompletionRequest request, RegistrySnapshot.ModelEntry entry) {
        Integer cap = request.maxTokens() != null ? request.maxTokens()
                : request.maxCompletionTokens() != null ? request.maxCompletionTokens()
                : entry == null ? null : entry.maxOutput();
        if (cap == null || cap <= 0) {
            return null;
        }
        if (request.maxTokens() != null && request.maxCompletionTokens() != null) {
            cap = Math.min(request.maxTokens(), request.maxCompletionTokens());
        }
        // both spellings carry the cap, so neither can let the provider exceed what was bounded
        ChatCompletionRequest capped = request.withMaxTokens(cap);
        return request.maxCompletionTokens() == null ? capped : capped.withMaxCompletionTokens(cap);
    }

    /** Micro-USD upper bound of sending {@code outbound} to {@code entry}; null when it cannot be bounded. */
    public static Long upperBoundMicros(RegistrySnapshot.ModelEntry entry, ChatCompletionRequest outbound) {
        if (entry == null || outbound == null || entry.inputPer1k() == null || entry.outputPer1k() == null
                || outbound.maxTokens() == null || outbound.maxTokens() <= 0
                || outbound.audio() != null || outbound.modalities() != null) {
            return null;
        }
        long prompt = PER_REQUEST;
        for (ChatMessage m : outbound.messages() == null ? java.util.List.<ChatMessage>of() : outbound.messages()) {
            if (m.contentParts() != null && m.contentParts().stream().anyMatch(p -> !"text".equals(p.type()))) {
                return null;   // an image is priced by the provider in ways a byte count does not bound
            }
            prompt += PER_MESSAGE + bytes(m.content()) + bytes(m.name());
            if (m.toolCalls() != null) {
                prompt += bytes(json(m.toolCalls()));
            }
        }
        if (outbound.tools() != null) {
            prompt += bytes(json(outbound.tools()));
        }
        long choices = outbound.n() == null || outbound.n() < 1 ? 1 : outbound.n();
        long completion = (long) outbound.maxTokens() * choices;
        BigDecimal usd = entry.inputPer1k().multiply(BigDecimal.valueOf(prompt))
                .add(entry.outputPer1k().multiply(BigDecimal.valueOf(completion)))
                .divide(BigDecimal.valueOf(1000));
        return usd.movePointRight(6).setScale(0, RoundingMode.CEILING).longValueExact();
    }

    private static long bytes(String s) {
        return s == null ? 0 : s.getBytes(StandardCharsets.UTF_8).length;
    }

    private static String json(Object o) {
        try {
            return JSON.writeValueAsString(o);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("could not size an auxiliary request", e);
        }
    }
}
