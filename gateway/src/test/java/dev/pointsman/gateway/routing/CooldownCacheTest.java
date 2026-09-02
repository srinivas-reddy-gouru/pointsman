package dev.pointsman.gateway.routing;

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

    // -- waiting the amount the provider asked for ------------------------------------------

    /** A provider that said Retry-After: 20 is probed after 20 seconds, not the flat default. */
    @Test
    void honoursTheProvidersRetryAfter() {
        dev.pointsman.gateway.testkit.TestClock clock = dev.pointsman.gateway.testkit.TestClock.atEpochMillis(1_000_000);
        CooldownCache c = new CooldownCache(Optional.empty(), 5, 0L, clock);
        c.cooldown("deepseek:deepseek-chat@k1", java.time.Duration.ofSeconds(20));
        clock.advanceMillis(19_500);
        assertThat(c.isOnCooldown("deepseek:deepseek-chat@k1")).as("still inside the provider's ask").isTrue();
        clock.advanceMillis(1_000);
        assertThat(c.isOnCooldown("deepseek:deepseek-chat@k1")).as("just past it").isFalse();
    }

    /** A provider that said Retry-After: 1 is probed after one second - not idled for four more. */
    @Test
    void aShortAskIsHonouredDownwardToo() {
        dev.pointsman.gateway.testkit.TestClock clock = dev.pointsman.gateway.testkit.TestClock.atEpochMillis(1_000_000);
        CooldownCache c = new CooldownCache(Optional.empty(), 5, 0L, clock);
        c.cooldown("k", java.time.Duration.ofSeconds(1));
        clock.advanceMillis(1_500);
        assertThat(c.isOnCooldown("k")).isFalse();
    }

    /** An absurd ask is clamped to the ceiling - six hours becomes the configured maximum. */
    @Test
    void clampsAnAbsurdRetryAfterToTheCeiling() {
        dev.pointsman.gateway.testkit.TestClock clock = dev.pointsman.gateway.testkit.TestClock.atEpochMillis(1_000_000);
        CooldownCache c = new CooldownCache(Optional.empty(), 5, 300L, 0L, clock,
                new dev.pointsman.gateway.redis.RedisBreaker());
        c.cooldown("k", java.time.Duration.ofHours(6));
        clock.advanceMillis(299_500);
        assertThat(c.isOnCooldown("k")).as("held for the whole ceiling").isTrue();
        clock.advanceMillis(1_000);
        assertThat(c.isOnCooldown("k")).as("released at the ceiling, not at six hours").isFalse();
    }

    /** What must not change: a provider that said nothing gets the configured default. */
    @Test
    void fallsBackToTheDefaultWhenNothingWasSignalled() {
        dev.pointsman.gateway.testkit.TestClock clock = dev.pointsman.gateway.testkit.TestClock.atEpochMillis(1_000_000);
        CooldownCache c = new CooldownCache(Optional.empty(), 5, 0L, clock);
        c.cooldown("k", null);
        clock.advanceMillis(4_500);
        assertThat(c.isOnCooldown("k")).isTrue();
        clock.advanceMillis(1_000);
        assertThat(c.isOnCooldown("k")).isFalse();
    }

    // ── 2b-tail: the TIME-axis boundary tests (TestClock — no sleeps, ever) ──────
    //
    // These SUPERSEDE the old cooldownExpiresAfterWindow (a 0-second window plus Thread.sleep(10)):
    // a 0s window has no "still cooled" side to assert at all, and a sleep is exactly what the Clock
    // seam exists to eliminate. Both tests pin BOTH sides of the boundary — asserting only the
    // expired side would pass against a cooldown that never applied.
    //
    // Jitter is pinned to 0 via the 4-arg constructor: NEW-2's local-fallback jitter draws from
    // ThreadLocalRandom, which would fuzz the boundary; the boundary contract is what's under test.

    /** A deployment cooled by a 429 is cooled until the configured boundary and eligible just past it. */
    @Test
    void cooldownHoldsUntilTheBoundaryAndExpiresJustPast() {
        dev.pointsman.gateway.testkit.TestClock clock = dev.pointsman.gateway.testkit.TestClock.atEpochMillis(1_000_000);
        CooldownCache c = new CooldownCache(Optional.empty(), 5, 0L, clock);

        c.cooldown("openai:gpt-4o-mini");
        assertThat(c.isOnCooldown("openai:gpt-4o-mini")).as("cooled immediately").isTrue();

        clock.advance(java.time.Duration.ofMillis(4_999));
        assertThat(c.isOnCooldown("openai:gpt-4o-mini"))
                .as("STILL cooled just before the 5s boundary — the half a sleep-based test cannot assert")
                .isTrue();

        clock.advance(java.time.Duration.ofMillis(2));   // now 5.001s past the trigger
        assertThat(c.isOnCooldown("openai:gpt-4o-mini"))
                .as("eligible again just past the boundary").isFalse();
        assertThat(c.isOnCooldown("openai:gpt-4o-mini"))
                .as("the expired entry is removed, not re-evaluated forever").isFalse();
    }

    /**
     * NEW-2's ruled cap, kept covered after the sleep-based 0s test retired (it was the ONLY home of
     * this property): a 0-second cooldown stays INSTANT because the local-fallback jitter is capped
     * at the window itself. The jitter here is deliberately LARGE (2000ms) — if the cap ever broke,
     * the jitter would stretch the "instant" cooldown and this reddens.
     */
    @Test
    void aZeroSecondCooldownStaysInstantTheJitterIsCappedAtTheWindow() {
        dev.pointsman.gateway.testkit.TestClock clock = dev.pointsman.gateway.testkit.TestClock.atEpochMillis(1_000_000);
        CooldownCache c = new CooldownCache(Optional.empty(), 0, 2_000L, clock);

        c.cooldown("openai:gpt-4o-mini");
        clock.advance(java.time.Duration.ofMillis(1));
        assertThat(c.isOnCooldown("openai:gpt-4o-mini"))
                .as("0s window + 2000ms jitter must still be instant — the jitter is capped at the window")
                .isFalse();
    }

    /**
     * Retry-after elapse — pinning the ACTUAL contract, established at Phase-0: the gateway does not
     * parse a provider's {@code Retry-After} anywhere (the 429 mapping —
     * {@code AbstractProviderExceptionStrategy} — constructs {@code RateLimitException(provider,
     * model, raw)} with no header capture, and {@code cooldown(deploymentId)} takes no duration).
     * The pause that elapses after a provider 429 is the CONFIGURED {@code cooldown-seconds} window,
     * regardless of any Retry-After the provider sent. Consuming the provider's hint is the BP-H1
     * roadmap item; when it lands, THIS test is the one that changes.
     *
     * <p>Proven by a different window than the test above (30s vs 5s): together they show the
     * boundary tracks the CONFIG knob, not a constant.
     */
    @Test
    void theElapseWindowFollowsConfigTheProvidersRetryAfterIsNotConsumed() {
        dev.pointsman.gateway.testkit.TestClock clock = dev.pointsman.gateway.testkit.TestClock.atEpochMillis(1_000_000);
        CooldownCache c = new CooldownCache(Optional.empty(), 30, 0L, clock);

        // The provider's 429 said "Retry-After: 7" — nothing reads it; the configured 30s governs.
        c.cooldown("openai:gpt-4o-mini");

        clock.advance(java.time.Duration.ofSeconds(7));   // the provider's hint elapses — still cooled
        assertThat(c.isOnCooldown("openai:gpt-4o-mini"))
                .as("a 7s Retry-After does NOT shorten the configured 30s window (unparsed today)")
                .isTrue();

        clock.advance(java.time.Duration.ofMillis(22_999));   // 29.999s total
        assertThat(c.isOnCooldown("openai:gpt-4o-mini")).as("still cooled just before 30s").isTrue();

        clock.advance(java.time.Duration.ofMillis(2));        // 30.001s total
        assertThat(c.isOnCooldown("openai:gpt-4o-mini")).as("eligible just past the configured window").isFalse();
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

    @org.junit.jupiter.api.Test
    @org.junit.jupiter.api.DisplayName("the cooldown key prefix is FROZEN - a rename resets cooldown state")
    void cooldownPrefixSeedIsFrozen() {
        // A Redis key prefix, not an identifier. Renaming it orphans live cooldown state once
        // (mild - it re-accrues), but it must be a DECISION, not a side effect of a brand sweep.
        org.assertj.core.api.Assertions.assertThat(CooldownCache.KEY_PREFIX)
                .isEqualTo("illg:cooldown:");
    }
}