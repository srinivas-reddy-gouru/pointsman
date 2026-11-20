package dev.pointsman.gateway.cache.verify;

import dev.pointsman.gateway.cache.content.ContentPart;
import dev.pointsman.gateway.cache.index.VectorIndex;

/**
 * Default {@link HitVerifier}: accepts every candidate that already cleared the cosine threshold,
 * i.e. preserves the pre-verification behaviour (threshold only). Selected when
 * {@code pointsman.cache.verification} is {@code none} or unset. Stores no query text.
 */
public class AcceptingHitVerifier implements HitVerifier {

    @Override
    public boolean accept(ContentPart queryPart, VectorIndex.VectorHit hit) {
        return true;
    }

    @Override
    public String id() {
        return "none";
    }
}
