package io.illg.gateway.security;

import io.illg.gateway.cache.CacheKeys;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * C-1 (headline 🔴) — RED-FIRST proof, OPERATOR-GATED. Under {@code require-virtual-key=false} every
 * anonymous caller is scoped to the constant tenant {@code _anon} ({@code ChatCompletionsController.tenantScope}
 * → {@code "_anon"}), which is folded into the cache key. So two DIFFERENT anonymous users sending the SAME
 * prompt compute the IDENTICAL cache key — user B reads user A's completion (cross-user content leak).
 *
 * <p>This asserts the SAFE design (two distinct anonymous callers must NOT share a cache key for the same
 * prompt) and therefore <b>fails against today's code</b> — the anon scope carries no per-caller salt.
 *
 * <p><b>@Disabled per the 2a ruling (five-axis-plan.md): STOP for the operator's ruling before any fix.</b>
 * Options: (a) anon requests bypass the cache; (b) a per-connection/per-request salt in the anon key;
 * (c) accept + document that {@code require-virtual-key=false} disables cross-request cache isolation.
 */
@Tag("security-guard")
@Disabled("C-1 operator-gated: RED against current code (all anon share the _anon cache namespace). "
        + "Enable after the ruling among bypass-cache / per-caller-salt / accept-and-document.")
class AnonCacheLeakRedFirstTest {

    @Test
    void twoDistinctAnonymousCallersDoNotShareACacheKeyForTheSamePrompt() {
        List<byte[]> samePrompt = List.of("what is the capital of France?".getBytes(StandardCharsets.UTF_8));

        // Both callers are anonymous → the controller scopes BOTH to the constant "_anon" tenant.
        String userA = CacheKeys.composite("_anon", "v1", "gpt-4o-mini", samePrompt);
        String userB = CacheKeys.composite("_anon", "v1", "gpt-4o-mini", samePrompt);

        assertThat(userB)
                .as("C-1: a second anonymous user must NOT land on the first anonymous user's cache entry")
                .isNotEqualTo(userA);   // RED today: identical, because the anon scope has no per-caller salt
    }
}
