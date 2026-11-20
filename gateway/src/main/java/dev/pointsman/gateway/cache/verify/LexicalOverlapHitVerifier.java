package dev.pointsman.gateway.cache.verify;

import dev.pointsman.gateway.cache.content.ContentPart;
import dev.pointsman.gateway.cache.index.VectorIndex;

import java.util.HashSet;
import java.util.List;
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
 * recall (a genuine paraphrase with different vocabulary will be rejected). The floor is tunable;
 * this verifier is the default.
 *
 * <p>Requires the original query text ({@link #requiresQueryText()} is {@code true}); when a
 * candidate has no stored {@code "q"} (e.g. written before verification was enabled), it is rejected:
 * an unverifiable answer must be recomputed. Digit-bearing tokens must also be identical, in order
 * and with repetitions preserved. Amounts, signs, ratios and identifiers must not be erased by a
 * high overlap score. This conservative check can reject valid paraphrases (e.g. punctuation changes
 * beside a number); it does not prove natural-language equivalence. Critical workloads should use
 * exact caching or no-store, not treat any cosine/lexical threshold as an equivalence proof.
 */
public class LexicalOverlapHitVerifier implements HitVerifier {

    private static final Pattern TOKEN = Pattern.compile("[\\p{L}\\p{N}]+");

    // Preserve surrounding non-whitespace characters: -100 != 100 and 1/2 != 2/1.
    private static final Pattern NON_SPACE_TOKEN = Pattern.compile("\\S+");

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
            return false; // unverifiable legacy entry: recompute rather than attest it
        }
        if (!numericTokens(text).equals(numericTokens(candidate))) {
            return false;
        }
        Set<String> queryWords = tokens(text);
        Set<String> candidateWords = tokens(candidate);
        // No lexical evidence is not agreement (e.g. two different emoji-only prompts).
        if (queryWords.isEmpty() || candidateWords.isEmpty()) {
            return text.equals(candidate);
        }
        return jaccard(queryWords, candidateWords) >= minOverlap;
    }

    private static List<String> numericTokens(String text) {
        // Scan each token once. A greedy "nonspace* digit nonspace*" search would retry at
        // every character of a long digit-free token, making verification quadratic.
        return NON_SPACE_TOKEN.matcher(text).results().map(java.util.regex.MatchResult::group)
                .filter(token -> token.codePoints().anyMatch(Character::isDigit)).toList();
    }

    private static Set<String> tokens(String s) {
        Set<String> out = new HashSet<>();
        var m = TOKEN.matcher(s.toLowerCase(Locale.ROOT));
        while (m.find()) {
            out.add(m.group());
        }
        return out;
    }

    /** |A ∩ B| / |A ∪ B| for nonempty sets; absent lexical evidence is gated by the caller. */
    private static double jaccard(Set<String> a, Set<String> b) {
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
