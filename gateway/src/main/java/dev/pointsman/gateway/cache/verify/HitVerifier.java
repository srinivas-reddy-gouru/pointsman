package dev.pointsman.gateway.cache.verify;

import dev.pointsman.gateway.cache.content.ContentPart;
import dev.pointsman.gateway.cache.index.VectorIndex;

/**
 * Secondary acceptance check applied to an L2 candidate <em>after</em> it clears the cosine
 * threshold — the "verification / reranking" stage of two-stage retrieval. Cosine recall is
 * permissive; a verifier raises precision by rejecting candidates that are close in embedding space
 * but not actually equivalent to the query (the classic semantic-cache false-positive).
 *
 * <p>Pluggable like the other cache seams and selected by {@code pointsman.cache.verification}:
 * {@code lexical} ({@link LexicalOverlapHitVerifier}, the DEFAULT when the property is unset) or
 * {@code none} (accept everything - pure cosine threshold, an explicit opt-out). Future verifiers
 * (cross-encoder, LLM-as-judge) slot in here without touching {@code SemanticCache}.
 */
public interface HitVerifier {

    /**
     * @param queryPart the part being looked up (carries the query text for text modalities)
     * @param hit       a candidate already at/above the cosine threshold; {@code hit.metadata()}
     *                  carries whatever {@link #requiresQueryText()} caused to be stored
     * @return {@code true} to accept the candidate as a real hit, {@code false} to reject it
     */
    boolean accept(ContentPart queryPart, VectorIndex.VectorHit hit);

    /**
     * Whether this verifier needs the original query text persisted alongside each vector (under the
     * {@code "q"} metadata key) to do its check. The interface default is {@code false}, but the
     * default BEAN is the lexical verifier, which returns {@code true} - so out of the box query text
     * IS stored in the index metadata. Only {@code pointsman.cache.verification=none} keeps prompts
     * out of the cache index.
     */
    default boolean requiresQueryText() {
        return false;
    }

    /**
     * Short stable name for disclosure surfaces (the admin pair-probe reports which verifier judged
     * the pair). The shipped verifiers use their config-selector values ({@code none} / {@code
     * lexical}); anything else defaults to {@code custom} rather than leaking a class name.
     */
    default String id() {
        return "custom";
    }
}
