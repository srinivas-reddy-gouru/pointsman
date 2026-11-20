package dev.pointsman.gateway.cache.content;

import dev.pointsman.gateway.cache.Modality;

/**
 * A typed unit of request content that the cache can fingerprint (L1) and embed (L2).
 *
 * <p>A {@link dev.pointsman.gateway.api.dto.ChatCompletionRequest} is flattened by
 * {@link ContentExtractor} into a list of parts. In v0.1 the whole conversation
 * collapses into a single {@link TextPart} ({@code ChatMessage.content} is a
 * {@code String}); once the DTO grows a multimodal {@code content[]}, one message
 * can yield a {@code TextPart} plus an {@link ImagePart}/{@link AudioPart}/{@link DocumentPart}.
 *
 * <p>The media-bearing parts carry raw bytes and/or a URI only as <em>key material</em>;
 * the cache never persists raw bytes (privacy + storage — see {@code docs/semantic-cache.md} E7).
 */
public sealed interface ContentPart
        permits ContentPart.TextPart,
                ContentPart.ImagePart,
                ContentPart.AudioPart,
                ContentPart.DocumentPart {

    /** The modality of this part — selects its fingerprinter, embedder, namespace, and threshold. */
    Modality modality();

    /** Plain text (v0.1: the canonicalised conversation). */
    record TextPart(String text) implements ContentPart {
        @Override public Modality modality() { return Modality.TEXT; }
    }

    /** An image part (v0.2). {@code bytes} may be {@code null} when only a URI was supplied. */
    record ImagePart(byte[] bytes, String mediaType, String uri) implements ContentPart {
        @Override public Modality modality() { return Modality.IMAGE; }
    }

    /** An audio part (v0.2). */
    record AudioPart(byte[] bytes, String mediaType, String uri) implements ContentPart {
        @Override public Modality modality() { return Modality.AUDIO; }
    }

    /** A document part (v0.2). {@code extractedText} is populated once a parser runs. */
    record DocumentPart(byte[] bytes, String mediaType, String uri, String extractedText)
            implements ContentPart {
        @Override public Modality modality() { return Modality.DOCUMENT; }
    }
}
