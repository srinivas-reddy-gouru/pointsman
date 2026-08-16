package dev.pointsman.gateway.cache.content;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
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
     * The <strong>question</strong> view for L2 semantic matching: <em>only the latest user turn</em>
     * (GPTCache's {@code last_content} best practice). Earlier turns and the system prompt are
     * <strong>not</strong> embedded — they define the conversational context / answer contract, not the
     * question being paraphrased, and folding them into the embedding is what makes long multi-turn
     * histories collide at cosine ≥ threshold (each appended turn barely moves the vector → false hit).
     * Instead the prior turns are pinned exactly via {@link #conversationPrefix} and the system prompt
     * via {@link #systemText}, both hashed into the L2 scope (see {@code docs/semantic-cache.md} §3.4).
     * Always returns exactly one {@link ContentPart.TextPart} (empty when there is no user turn).
     */
    public List<ContentPart> extractQuery(ChatCompletionRequest request) {
        List<ChatMessage> msgs = request.messages();
        int last = lastUserIndex(msgs);
        String text = last < 0 ? "" : render(msgs.get(last));
        return List.of(new ContentPart.TextPart(text.strip()));
    }

    /**
     * The <strong>conversation context</strong> that precedes the latest user turn: every non-system
     * message before it, rendered {@code "<role>: <content>"} and newline-joined, in order. Hashed into
     * the L2 contract scope so semantic matching only ever collapses paraphrases asked <em>after an
     * identical prior conversation</em> — a follow-up turn lands in a new scope (its prefix grew), so it
     * can never be served the previous turn's answer, and two different histories that end with the same
     * words stay in different scopes. Empty for a single-turn request (the high-value cache case, where
     * all single-turn questions share one scope and match purely on the question text).
     */
    public String conversationPrefix(ChatCompletionRequest request) {
        List<ChatMessage> msgs = request.messages();
        int last = lastUserIndex(msgs);
        if (last <= 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < last; i++) {
            ChatMessage m = msgs.get(i);
            if (isSystem(m)) {
                continue; // system is scoped separately via systemText
            }
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(render(m));
        }
        return sb.toString();
    }

    /**
     * Like {@link #conversationPrefix} but only the <strong>last {@code n}</strong> non-system turns
     * before the latest user turn (newest n, in order). Used by {@code ContextMode.RECENT_WINDOW} to
     * scope by recent context only, so stale older turns don't fragment the L2 bucket. {@code n <= 0}
     * or no prior turns → empty string (behaves like a single-turn / no-context request).
     */
    public String recentTurns(ChatCompletionRequest request, int n) {
        if (n <= 0) {
            return "";
        }
        List<ChatMessage> msgs = request.messages();
        int last = lastUserIndex(msgs);
        if (last <= 0) {
            return "";
        }
        java.util.ArrayDeque<String> recent = new java.util.ArrayDeque<>();
        for (int i = last - 1; i >= 0 && recent.size() < n; i--) {
            ChatMessage m = msgs.get(i);
            if (isSystem(m)) {
                continue; // system is scoped separately via systemText
            }
            recent.addFirst(render(m)); // prepend so final order is oldest→newest
        }
        return String.join("\n", recent);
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

    /** Index of the last {@code user} message (the current question), or {@code -1} if none. */
    private static int lastUserIndex(List<ChatMessage> msgs) {
        for (int i = msgs.size() - 1; i >= 0; i--) {
            if (isUser(msgs.get(i))) {
                return i;
            }
        }
        return -1;
    }

    /** Render one message as {@code "<role>: <normalised-content>"} (the canonical line form). */
    private static String render(ChatMessage m) {
        String role = m.role() == null ? "" : m.role().trim();
        return role + ": " + normalise(m.content());
    }

    /** OpenAI uses {@code system}; newer models use {@code developer} for the same role. */
    private static boolean isSystem(ChatMessage m) {
        String role = m.role() == null ? "" : m.role().trim().toLowerCase(Locale.ROOT);
        return role.equals("system") || role.equals("developer");
    }

    private static boolean isUser(ChatMessage m) {
        String role = m.role() == null ? "" : m.role().trim().toLowerCase(Locale.ROOT);
        return role.equals("user");
    }

    /** Trim and collapse internal whitespace; preserve case and punctuation (L1 is exact). */
    static String normalise(String s) {
        if (s == null || s.isBlank()) {
            return "";
        }
        return WS.matcher(s.trim()).replaceAll(" ");
    }
}
