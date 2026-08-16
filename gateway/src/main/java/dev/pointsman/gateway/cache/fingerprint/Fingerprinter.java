package dev.pointsman.gateway.cache.fingerprint;

import dev.pointsman.gateway.cache.Modality;
import dev.pointsman.gateway.cache.content.ContentPart;

/**
 * L1 driver: produces deterministic bytes for a {@link ContentPart} so identical content
 * collides on exact match. One implementation per modality.
 *
 * <p>v0.1: {@link TextFingerprinter} (SHA-256 of the canonical text). v0.2 adds an image
 * fingerprinter (byte hash + perceptual hash) and an audio fingerprinter (byte hash).
 */
public interface Fingerprinter {

    /**
     * @param part a part whose {@link ContentPart#modality()} equals {@link #modality()}
     * @return deterministic fingerprint bytes (e.g. a SHA-256 digest)
     * @throws IllegalArgumentException if {@code part} is not the supported modality
     */
    byte[] fingerprint(ContentPart part);

    /** The modality this fingerprinter handles. */
    Modality modality();
}
