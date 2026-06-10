package io.illg.gateway.cache.fingerprint;

import io.illg.gateway.cache.CacheKeys;
import io.illg.gateway.cache.Modality;
import io.illg.gateway.cache.content.ContentPart;
import org.springframework.stereotype.Component;

/**
 * Text L1 fingerprinter: SHA-256 of the (already canonicalised) text.
 *
 * <p>The text arriving here has been trimmed and whitespace-collapsed by
 * {@link io.illg.gateway.cache.content.ContentExtractor}; case and punctuation are
 * preserved so L1 is a true exact match.
 */
@Component
public class TextFingerprinter implements Fingerprinter {

    @Override
    public byte[] fingerprint(ContentPart part) {
        if (!(part instanceof ContentPart.TextPart(String text))) {
            throw new IllegalArgumentException(
                    "TextFingerprinter cannot fingerprint " + part.modality());
        }
        return CacheKeys.sha256(text);
    }

    @Override
    public Modality modality() {
        return Modality.TEXT;
    }
}
