package dev.pointsman.gateway.cache.embed;

import java.util.concurrent.Semaphore;
import java.util.function.ToIntFunction;

/** Bounds optional native cache-eligibility work before allocating a full tokenization. */
final class MiniLmWindowCheck {
    static final int DEFAULT_MAX_CHARACTERS = 16_384;
    static final int DEFAULT_MAX_CONCURRENT = 2;

    private final int maxCharacters;
    private final int maxTokens;
    private final Semaphore slots;
    private final ToIntFunction<String> count;

    MiniLmWindowCheck(int maxCharacters, int maxConcurrent, int maxTokens, ToIntFunction<String> count) {
        validateLimits(maxCharacters, maxConcurrent);
        this.maxCharacters = maxCharacters;
        this.maxTokens = maxTokens;
        this.slots = new Semaphore(maxConcurrent);
        this.count = count;
    }

    static void validateLimits(int maxCharacters, int maxConcurrent) {
        if (maxCharacters < 1 || maxConcurrent < 1) {
            throw new IllegalArgumentException("MiniLM max-check-characters and max-concurrent-window-checks must be positive");
        }
    }

    boolean fits(String text) {
        // A conservative cache bypass is safe. Never truncate and then accept a
        // prefix as evidence that the whole prompt fits the embedding window.
        if (text.length() > maxCharacters || !slots.tryAcquire()) return false;
        try {
            return count.applyAsInt(text) <= maxTokens;
        } finally {
            slots.release();
        }
    }
}
