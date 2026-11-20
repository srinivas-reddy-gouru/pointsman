package dev.pointsman.gateway.security;

import dev.pointsman.gateway.cache.CacheKeys;
import dev.pointsman.gateway.cache.CacheScopes;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * C-1 (headline 🔴) — the anon cross-user cache leak, RED-FIRST then FIXED. Under
 * {@code require-virtual-key=false} every anonymous caller used to share the constant {@code _anon} cache
 * scope, so two different anonymous users sending the SAME prompt computed the IDENTICAL cache key — user B
 * read user A's completion.
 *
 * <p><b>Ruling (2026-07-06): per-caller salt.</b> {@link CacheScopes#anonScope()} now appends a per-request
 * salt, so two anonymous requests get distinct scopes → distinct keys → no sharing. This test was RED before
 * the fix (two constant {@code _anon} scopes collided); it is now GREEN and stays as the regression guard.
 *
 * <p><b>Mutation (remove the fix → red):</b> make {@code anonScope()} return the constant {@code _anon} and
 * the two scopes collide again — this reddens.
 */
@Tag("security-guard")
class AnonCacheLeakRedFirstTest {

    @Test
    void twoDistinctAnonymousCallersDoNotShareACacheKeyForTheSamePrompt() {
        List<byte[]> samePrompt = List.of("what is the capital of France?".getBytes(StandardCharsets.UTF_8));

        // Two anonymous callers → two fresh per-request anon scopes (the C-1 fix).
        String userA = CacheKeys.composite(CacheScopes.anonScope(), "v1", "gpt-4o-mini", samePrompt);
        String userB = CacheKeys.composite(CacheScopes.anonScope(), "v1", "gpt-4o-mini", samePrompt);

        assertThat(userB)
                .as("C-1: a second anonymous user must NOT land on the first anonymous user's cache entry")
                .isNotEqualTo(userA);
    }
}
