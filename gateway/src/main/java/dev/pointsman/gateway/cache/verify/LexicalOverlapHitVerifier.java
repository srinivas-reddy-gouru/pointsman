package dev.pointsman.gateway.cache.verify;

import dev.pointsman.gateway.cache.content.ContentPart;
import dev.pointsman.gateway.cache.index.VectorIndex;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Lexical-overlap {@link HitVerifier}: accepts a candidate only if its stored query text shares at
 * least {@code minOverlap} of its word tokens with the incoming query (Jaccard over token sets).
 *
 * <h2>Why pair this with a semantic embedder</h2>
 * <p>A semantic embedder (MiniLM) can rate two prompts as close even when they share almost no words
 * — sometimes a true paraphrase, sometimes an over-generalisation ("how to reset my password" vs
 * "how to change my username"). Requiring a floor of literal word overlap catches the latter. It is
 * the precision half of the lexical-plus-semantic combination: it raises precision at the cost of
 * recall (a genuine paraphrase with different vocabulary will be rejected), so it is opt-in and the
 * floor is tunable.
 *
 * <p>Requires the original query text ({@link #requiresQueryText()} is {@code true}); when a
 * candidate has no stored {@code "q"} (e.g. written before verification was enabled) it is accepted
 * rather than blocked, so enabling verification never strands existing entries.
 */
public class LexicalOverlapHitVerifier implements HitVerifier {

    private static final Pattern TOKEN = Pattern.compile("[\\p{Alnum}]+");

    private final double minOverlap;

    public LexicalOverlapHitVerifier(double minOverlap) {
        this.minOverlap = minOverlap;
    }

    @Override
    public boolean requiresQueryText() {
        return true;
    }

    @Override
    public String id() {
        return "lexical";
    }

    @Override
    public boolean accept(ContentPart queryPart, VectorIndex.VectorHit hit) {
        if (!(queryPart instanceof ContentPart.TextPart(String text))) {
            return true; // non-text part: nothing to compare lexically, defer to the embedder
        }
        String candidate = hit.metadata().get("q");
        if (candidate == null) {
            return true; // no stored text → don't block (entry predates verification)
        }
        return jaccard(tokens(text), tokens(candidate)) >= minOverlap;
    }

    private static Set<String> tokens(String s) {
        Set<String> out = new HashSet<>();
        var m = TOKEN.matcher(s.toLowerCase(Locale.ROOT));
        while (m.find()) {
            out.add(m.group());
        }
        return out;
    }

    /** |A ∩ B| / |A ∪ B|; 1.0 for two empty sets (degenerate but never rejected). */
    private static double jaccard(Set<String> a, Set<String> b) {
        if (a.isEmpty() && b.isEmpty()) {
            return 1.0;
        }
        int intersection = 0;
        for (String t : a) {
            if (b.contains(t)) {
                intersection++;
            }
        }
        int union = a.size() + b.size() - intersection;
        return union == 0 ? 0.0 : (double) intersection / union;
    }
}
