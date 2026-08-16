package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.api.dto.ChatCompletionResponse;

/**
 * Outcome of a cache lookup. {@code source} matches the {@code X-Cache} response header value.
 *
 * @param hit        whether a usable cached response was found
 * @param source     {@code "HIT-L1" | "HIT-L2" | "MISS"}
 * @param modality   the matched modality on an L2 hit; {@code null} on L1 hit / miss
 * @param similarity {@code 1.0} for L1, the cosine score for L2, {@code NaN} on miss
 * @param response   the cached response on a hit; {@code null} on miss
 */
public record CacheResult(
        boolean hit,
        String source,
        Modality modality,
        double similarity,
        ChatCompletionResponse response) {

    public static CacheResult miss() {
        return new CacheResult(false, "MISS", null, Double.NaN, null);
    }

    public static CacheResult l1(ChatCompletionResponse response) {
        return new CacheResult(true, "HIT-L1", null, 1.0, response);
    }

    public static CacheResult l2(Modality modality, double similarity, ChatCompletionResponse response) {
        return new CacheResult(true, "HIT-L2", modality, similarity, response);
    }
}
