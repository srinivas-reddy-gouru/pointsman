package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.api.dto.ChatCompletionResponse;

/** Test access to the cache's one cacheability chokepoint ({@code CacheService.isCacheable}). */
public final class CacheServiceAccess {
    private CacheServiceAccess() {
    }

    public static boolean cacheable(ChatCompletionResponse response) {
        return CacheService.isCacheable(response);
    }
}
