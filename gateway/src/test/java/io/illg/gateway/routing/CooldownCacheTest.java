package io.illg.gateway.routing;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link CooldownCache} — in-memory path (no Redis in the test profile).
 *
 * <p>All tests use {@code Optional.empty()} for the Redis template, which exercises the local
 * {@link java.util.concurrent.ConcurrentHashMap} fallback. The Redis-backed path is equivalent
 * by design and is covered by integration tests that spin up a real Redis instance.
 */
class CooldownCacheTest {

    private CooldownCache cache(int seconds) {
        return new CooldownCache(Optional.empty(), seconds);
    }

    // ── Basic cooldown lifecycle ──────────────────────────────────────────────

    @Test
    void freshProviderIsNotOnCooldown() {
        assertThat(cache(5).isOnCooldown("openai")).isFalse();
    }

    @Test
    void providerIsOnCooldownImmediatelyAfterTrigger() {
        CooldownCache c = cache(5);
        c.cooldown("openai");
        assertThat(c.isOnCooldown("openai")).isTrue();
    }

    @Test
    void cooldownExpiresAfterWindow() throws InterruptedException {
        // Use a 0-second window so the expiry fires without sleeping.
        CooldownCache c = cache(0);
        c.cooldown("openai");
        // The expiry instant is Instant.now() + 0s — already past on the next call.
        Thread.sleep(10);
        assertThat(c.isOnCooldown("openai")).isFalse();
    }

    // ── Provider isolation ────────────────────────────────────────────────────

    @Test
    void cooldownIsIsolatedPerProvider() {
        CooldownCache c = cache(5);
        c.cooldown("openai");

        assertThat(c.isOnCooldown("openai")).isTrue();
        assertThat(c.isOnCooldown("anthropic")).isFalse();   // different provider — unaffected
        assertThat(c.isOnCooldown("ollama")).isFalse();
    }

    @Test
    void multipleProvidersCanBeOnCooldownSimultaneously() {
        CooldownCache c = cache(5);
        c.cooldown("openai");
        c.cooldown("anthropic");

        assertThat(c.isOnCooldown("openai")).isTrue();
        assertThat(c.isOnCooldown("anthropic")).isTrue();
        assertThat(c.isOnCooldown("ollama")).isFalse();
    }

    // ── Repeated triggers ─────────────────────────────────────────────────────

    @Test
    void repeatedCooldownCallsOnSameProviderAreIdempotent() {
        CooldownCache c = cache(5);
        c.cooldown("openai");
        c.cooldown("openai");   // second call just refreshes the window
        assertThat(c.isOnCooldown("openai")).isTrue();
    }
}
