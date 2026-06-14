package io.illg.gateway.cache.content;

import io.illg.gateway.api.dto.ChatCompletionRequest;
import io.illg.gateway.api.dto.ChatMessage;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Flattens a {@link ChatCompletionRequest} into the list of {@link ContentPart}s the
 * cache operates on.
 *
 * <h2>v0.1 behaviour (text-only)</h2>
 * <p>{@code ChatMessage.content} is a plain {@code String}, so the whole conversation
 * canonicalises into a <strong>single</strong> {@link ContentPart.TextPart}: each message
 * rendered as {@code "<role>: <normalised-content>"}, joined by newlines, in order.
 * Role and order are part of the key (a changed system prompt correctly misses — see
 * {@code docs/semantic-cache.md} E5).
 *
 * <h2>Future (multimodal)</h2>
 * <p>When the DTO grows a {@code content[]} array, a single message can emit a
 * {@code TextPart} plus an {@code ImagePart}/{@code AudioPart}/{@code DocumentPart}; this
 * class is the one place that mapping changes — nothing downstream assumes a single part.
 */
@Component
public class ContentExtractor {

    private static final Pattern WS = Pattern.compile("\\s+");

    /**
     * @return one or more parts; never empty for a valid request. v0.1 always returns
     *         exactly one {@link ContentPart.TextPart}.
     */
    public List<ContentPart> extract(ChatCompletionRequest request) {
        StringBuilder sb = new StringBuilder();
        for (ChatMessage m : request.messages()) {
            String role = m.role() == null ? "" : m.role().trim();
            sb.append(role).append(": ").append(normalise(m.content())).append('\n');
        }
        return List.of(new ContentPart.TextPart(sb.toString().strip()));
    }

    /**
     * The <strong>question</strong> view for L2 semantic matching: the non-system turns only
     * (user + assistant), flattened like {@link #extract} but with system/developer messages
     * dropped. The system prompt is excluded here because it defines the <em>answer contract</em>,
     * not the question being paraphrased — it is captured exactly by {@link #systemText} and folded
     * into the cache scope instead (Portkey-style: exclude the system message from similarity, scope
     * by it). Always returns exactly one {@link ContentPart.TextPart} (possibly empty).
     */
    public List<ContentPart> extractQuery(ChatCompletionRequest request) {
        StringBuilder sb = new StringBuilder();
        for (ChatMessage m : request.messages()) {
            if (isSystem(m)) {
                continue;
            }
            String role = m.role() == null ? "" : m.role().trim();
            sb.append(role).append(": ").append(normalise(m.content())).append('\n');
        }
        return List.of(new ContentPart.TextPart(sb.toString().strip()));
    }

    /**
     * Concatenated, normalised text of all system/developer messages, in order — the part of the
     * request that controls the <em>shape</em> of the answer (persona, length, format). Hashed into
     * the L2 contract scope so that changing it forces a cache miss. Empty string when none.
     */
    public String systemText(ChatCompletionRequest request) {
        StringBuilder sb = new StringBuilder();
        for (ChatMessage m : request.messages()) {
            if (!isSystem(m)) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(normalise(m.content()));
        }
        return sb.toString();
    }

    /** OpenAI uses {@code system}; newer models use {@code developer} for the same role. */
    private static boolean isSystem(ChatMessage m) {
        String role = m.role() == null ? "" : m.role().trim().toLowerCase(Locale.ROOT);
        return role.equals("system") || role.equals("developer");
    }

    /** Trim and collapse internal whitespace; preserve case and punctuation (L1 is exact). */
    static String normalise(String s) {
        if (s == null || s.isBlank()) {
            return "";
        }
        return WS.matcher(s.trim()).replaceAll(" ");
    }
}
