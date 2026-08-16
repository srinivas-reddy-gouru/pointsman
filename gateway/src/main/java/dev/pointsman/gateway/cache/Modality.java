package dev.pointsman.gateway.cache;

/**
 * The modality of a {@link dev.pointsman.gateway.cache.content.ContentPart}.
 *
 * <p>Each modality owns its own L2 vector namespace, embedding dimension, and
 * similarity threshold — a 384-d text vector and a 512-d CLIP image vector are
 * incomparable, so they never share an index (see {@code docs/semantic-cache.md} §6).
 *
 * <p>v0.1 ships {@link #TEXT} only; {@link #IMAGE}, {@link #AUDIO}, {@link #DOCUMENT}
 * are declared now so the modality seams compile, and gain real embedders in v0.2.
 */
public enum Modality {
    TEXT,
    IMAGE,
    AUDIO,
    DOCUMENT;

    /** Lower-case namespace token, e.g. {@code "text"}, used in Redis/L2 keys. */
    public String token() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
