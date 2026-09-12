package dev.pointsman.gateway.cache.content;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import dev.pointsman.gateway.cache.CacheKeys;

/**
 * Flattens a {@link ChatCompletionRequest} into the list of {@link ContentPart}s the
 * cache operates on.
 *
 * <h2>What the canonical form contains (September 2026 review, slice 3)</h2>
 * <p>The whole conversation canonicalises into a <strong>single</strong>
 * {@link ContentPart.TextPart}: each message rendered as one line, joined by newlines, in
 * order. A line carries EVERYTHING that makes the message what it is: the role; the text,
 * trimmed at the ends and otherwise byte-exact (ruling R3: L1 is exact, and a program that
 * differs only in indentation is a different program - until this slice every run of
 * whitespace collapsed to one space); the identity of every image part, in order (a data URI
 * by its hash, a remote URL by the URL itself - and a remote URL makes the request
 * cache-INELIGIBLE, see {@link #hasMutableImage}, because its content can change under the
 * cache); the tool calls an assistant turn made (id, type, name and arguments); and a tool
 * turn's {@code tool_call_id} and {@code name}. Until this slice image parts and tool-call
 * history were not in the key at all, so a changed image or changed tool arguments shared an
 * entry.
 *
 * <p>Role and order are part of the key (a changed system prompt correctly misses, see
 * {@code docs/semantic-cache.md} E5). The DTO's {@code contentParts} carry the image parts
 * (vision shipped on the OpenAI-compatible path); this class is the one place the mapping to
 * cache identity lives, and nothing downstream assumes a single part.
 */
@Component
public class ContentExtractor {

    /**
     * @return one or more parts; never empty for a valid request. v0.1 always returns
     *         exactly one {@link ContentPart.TextPart}.
     */
    public List<ContentPart> extract(ChatCompletionRequest request) {
        StringBuilder sb = new StringBuilder();
        for (ChatMessage m : request.messages()) {
            sb.append(render(m)).append('\n');
        }
        return List.of(new ContentPart.TextPart(sb.toString().strip()));
    }

    /** Whether any message carries an image by REMOTE URL, whose bytes can change under the
     *  cache: such a request is cache-ineligible (a data URI is hashed into the key instead). */
    public static boolean hasMutableImage(ChatCompletionRequest request) {
        for (ChatMessage m : request.messages()) {
            for (dev.pointsman.gateway.api.dto.ContentPart p : m.contentParts()) {
                if (p.isImage() && p.imageUrl() != null && p.imageUrl().url() != null
                        && !p.imageUrl().url().startsWith("data:")) {
                    return true;
                }
            }
        }
        return false;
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
        // The question is the TEXT: an image identity is not a paraphrasable word, so it goes to
        // the contract scope (imageIdentities) rather than into the vector, where a wordpiece
        // embedder would score two hashes as noise on identical text.
        String text = last < 0 ? "" : render(msgs.get(last), false);
        return List.of(new ContentPart.TextPart(text.strip()));
    }

    /**
     * Every image identity in the conversation, in order (G02): a data URI by its hash, a remote
     * URL by the URL (such a request is cache-ineligible anyway, see {@link #hasMutableImage}).
     * Folded into the L2 contract scope so a paraphrase of the same question about a DIFFERENT
     * picture lands in a different partition rather than matching by text.
     */
    public String imageIdentities(ChatCompletionRequest request) {
        StringBuilder sb = new StringBuilder();
        for (ChatMessage m : request.messages()) {
            for (dev.pointsman.gateway.api.dto.ContentPart p : m.contentParts()) {
                if (p.isImage()) {
                    if (sb.length() > 0) {
                        sb.append(' ');
                    }
                    sb.append(imageIdentity(p));
                }
            }
        }
        return sb.toString();
    }

    private static String imageIdentity(dev.pointsman.gateway.api.dto.ContentPart p) {
        String url = p.imageUrl() == null ? null : p.imageUrl().url();
        if (url == null) {
            return "none";
        }
        return url.startsWith("data:") ? "sha256=" + CacheKeys.hex(CacheKeys.sha256(url)) : "url=" + url;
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
     * The turns AFTER the latest user turn - an assistant tool call awaiting its result, a tool
     * result awaiting the model's next move. They are not the question (the semantic tier embeds
     * the latest user turn) and they were in no scope at all until the September 2026 review
     * (G02): two conversations that asked the same question and then received different tool
     * results shared a semantic entry. Folded into the L2 contract scope beside the prefix.
     * Empty when the user turn is the last message, which is the common case.
     */
    public String conversationSuffix(ChatCompletionRequest request) {
        List<ChatMessage> msgs = request.messages();
        int last = lastUserIndex(msgs);
        if (last < 0 || last == msgs.size() - 1) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = last + 1; i < msgs.size(); i++) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(render(msgs.get(i)));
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

    /**
     * Render one message as its canonical line: {@code "<role>: <content>"} followed, when
     * present, by the image identities, the tool calls and the tool-turn correlation - every
     * field that makes two messages different requests. The suffixes are absent when the fields
     * are, so a plain text conversation renders exactly as it always did (apart from R3).
     */
    private static String render(ChatMessage m) {
        return render(m, true);
    }

    /** {@code withMedia} false renders the text and tool fields only: the embedded question. */
    private static String render(ChatMessage m, boolean withMedia) {
        String role = m.role() == null ? "" : m.role().trim();
        StringBuilder sb = new StringBuilder(role).append(": ").append(normalise(m.content()));
        for (dev.pointsman.gateway.api.dto.ContentPart p : m.contentParts()) {
            if (p.isImage()) {
                if (withMedia) {
                    sb.append(" [image:").append(imageIdentity(p)).append(']');
                }
            } else if (!p.isText()) {
                sb.append(" [").append(p.type()).append(']');
            }
        }
        if (m.toolCalls() != null && !m.toolCalls().isEmpty()) {
            sb.append(" [tool_calls:");
            for (dev.pointsman.gateway.api.dto.ToolCall call : m.toolCalls()) {
                var fn = call.function();
                sb.append(' ').append(call.id()).append(':').append(call.type()).append(':')
                  .append(fn == null ? "" : fn.name()).append(':')
                  .append(fn == null || fn.arguments() == null ? "" : fn.arguments()).append(';');
            }
            sb.append(']');
        }
        if (m.toolCallId() != null) {
            sb.append(" [tool_call_id:").append(m.toolCallId()).append(']');
        }
        if (m.name() != null) {
            sb.append(" [name:").append(m.name()).append(']');
        }
        return sb.toString();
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

    /** Trim the ends only (ruling R3): inside the text every byte stays, so L1 is exact. */
    static String normalise(String s) {
        if (s == null || s.isBlank()) {
            return "";
        }
        return s.strip();
    }
}
