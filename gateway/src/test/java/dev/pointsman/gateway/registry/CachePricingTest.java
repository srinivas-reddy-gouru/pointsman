package dev.pointsman.gateway.registry;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.observability.CachePricingObserver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Three-band prompt pricing, and the ruling that an UNDECLARED cache rate falls back to input.
 *
 * <p>Base input reproduces the previous arithmetic exactly and errs by overstating, so a budget
 * refuses early rather than late. Zero would have re-introduced, by default, the Anthropic defect
 * this work exists to remove. But the fallback is not free — with no declared rates a heavily
 * cached model prices identically to an uncached one, so the router's cost signal is blind on
 * exactly the traffic where the saving is largest. That is why it announces.
 */
class CachePricingTest {

    private static RegistrySnapshot snapshotWith(BigDecimal cacheRead, BigDecimal cacheWrite) {
        var entry = new RegistrySnapshot.ModelEntry(
                "openai", "m", new BigDecimal("10.00"), new BigDecimal("30.00"),
                128000, 4096, Map.of(), null, null, List.of(),
                Lifecycle.ACTIVE, null, null, null, null, cacheRead, cacheWrite);
        return new RegistrySnapshot(1L, Map.of("m", entry), Map.of(), List.of(), Map.of(), Map.of());
    }

    @Test
    @DisplayName("declared rates price the three prompt bands separately")
    void declaredRatesPriceEachBand() {
        var snap = snapshotWith(new BigDecimal("1.00"), new BigDecimal("12.50"));

        // 100 uncached @10 + 1000 read @1 + 200 write @12.50 + 50 out @30 = 1000+1000+2500+1500
        assertThat(snap.cost("m", 100, 1000, 200, 50))
                .isEqualByComparingTo(new BigDecimal("6.000000"));
    }

    @Test
    @DisplayName("UNDECLARED rates price cached tokens at INPUT - today's arithmetic, exactly")
    void undeclaredFallsBackToInput() {
        var undeclared = snapshotWith(null, null);
        var flat = undeclared.cost("m", 100, 1000, 200, 50);

        // Identical to pricing the whole 1300 prompt tokens at the input rate, which is what the
        // pre-cache-aware code did: 1300*10 + 50*30 = 13000 + 1500.
        assertThat(flat)
                .as("the fallback must reproduce the previous number, not approximate it - "
                        + "otherwise upgrading silently re-prices every model")
                .isEqualByComparingTo(undeclared.cost("m", 1300, 50));
        assertThat(flat).isEqualByComparingTo(new BigDecimal("14.500000"));
    }

    @Test
    @DisplayName("a cache read is CHEAPER once declared - the saving the ledger could not see")
    void declaringRatesMakesTheSavingVisible() {
        var declared = snapshotWith(new BigDecimal("1.00"), new BigDecimal("12.50"));
        var undeclared = snapshotWith(null, null);

        assertThat(declared.cost("m", 100, 1000, 0, 50))
                .as("9x cheaper on the cached band; undeclared, the two are indistinguishable")
                .isLessThan(undeclared.cost("m", 100, 1000, 0, 50));
    }

    // ── the announcement: evidence-based, once, both consequences ─────────────

    @Test
    @DisplayName("no announcement without evidence - an uncached call proves nothing")
    void silentWhenNoCachedTokensWereServed() {
        var meters = new SimpleMeterRegistry();
        var observer = new CachePricingObserver(meters);
        var entry = snapshotWith(null, null).entry("m");

        observer.observe("m", new Usage(100, 50, 150), entry);

        assertThat(meters.get("pointsman.pricing.cache_rates_undeclared").gauge().value())
                .as("boot cannot know whether a model's traffic is cached - only traffic can, so "
                        + "an uncached call must leave the gauge alone")
                .isEqualTo(0.0);
    }

    @Test
    @DisplayName("cached tokens with no declared rates raise the gauge; declaring them lowers it")
    void theGaugeTracksTheDegradedState() {
        var meters = new SimpleMeterRegistry();
        var observer = new CachePricingObserver(meters);
        var cached = new Usage(1100, 50, 1150, 100, 1000, null);

        observer.observe("m", cached, snapshotWith(null, null).entry("m"));
        assertThat(meters.get("pointsman.pricing.cache_rates_undeclared").gauge().value())
                .as("evidence arrived: this model IS being mispriced right now")
                .isEqualTo(1.0);

        observer.observe("m", cached, snapshotWith(null, null).entry("m"));
        assertThat(meters.get("pointsman.pricing.cache_rates_undeclared").gauge().value())
                .as("once per model, not per request - a per-request warning trains operators to "
                        + "filter the channel the real signal arrives on")
                .isEqualTo(1.0);

        observer.observe("m", cached,
                snapshotWith(new BigDecimal("1.00"), new BigDecimal("12.50")).entry("m"));
        assertThat(meters.get("pointsman.pricing.cache_rates_undeclared").gauge().value())
                .as("state-change-loud in BOTH directions: recovery is reported, not just onset")
                .isEqualTo(0.0);
    }
}
