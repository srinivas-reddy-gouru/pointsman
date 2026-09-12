package dev.pointsman.gateway.cache.fingerprint;

import dev.pointsman.gateway.cache.CacheKeys;
import dev.pointsman.gateway.cache.Modality;
import dev.pointsman.gateway.cache.content.ContentPart;
import org.springframework.stereotype.Component;

/**
 * Text L1 fingerprinter: SHA-256 of the (already canonicalised) text.
 *
 * <p>The text arriving here has been canonicalised by
 * {@link dev.pointsman.gateway.cache.content.ContentExtractor}: trimmed at the ends only, every
 * inner byte, image identity and tool call preserved (ruling R3), so L1 is a true exact match.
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
