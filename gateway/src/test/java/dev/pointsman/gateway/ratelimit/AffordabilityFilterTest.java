package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.registry.CapabilityVector;
import dev.pointsman.gateway.registry.CapabilityVector.Modality;
import dev.pointsman.gateway.registry.Lifecycle;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.Requirements;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * T-10 unit — REQ-S4-01/03/05: the pure affordability filter. Prices each candidate off the snapshot,
 * keeps those ≤ the tightest remaining balance, orders cheapest-first; unlimited (empty remaining) is a
 * no-op; image/tool requests carry the conservative over-estimate (B-5).
 */
class AffordabilityFilterTest {

    private final AffordabilityFilter filter = new AffordabilityFilter(new BigDecimal("2.0"));

    /** cheap = $0.001/1k in+out; mid = $0.01; premium = $0.10. Priced per 1k tokens. */
    private static RegistrySnapshot snapshot() {
        Map<String, RegistrySnapshot.ModelEntry> models = new java.util.HashMap<>();
        models.put("cheap", entry("cheap", "0.001", "0.001"));
        models.put("mid", entry("mid", "0.01", "0.01"));
        models.put("premium", entry("premium", "0.10", "0.10"));
        return new RegistrySnapshot(1, models, Map.of(), List.of(), Map.of(), Map.of());
    }

    private static RegistrySnapshot.ModelEntry entry(String id, String in, String out) {
        return new RegistrySnapshot.ModelEntry("openai", id, new BigDecimal(in), new BigDecimal(out),
                128_000, 4096, Map.of(), null, null, List.of(), Lifecycle.ACTIVE, null, null, null,
                CapabilityVector.NONE);
    }

    private static List<RouteCandidate> all() {
        return List.of(RouteCandidate.of("openai", "premium"),
                RouteCandidate.of("openai", "mid"),
                RouteCandidate.of("openai", "cheap"));
    }

    private static final Requirements TEXT = Requirements.none();
    private static final Requirements IMAGE =
            new Requirements(Set.of(Modality.IMAGE), false, false, false, 0L, null);

    @Test
    void unlimitedIsANoOpButNormalizesOrderNothing() {
        List<RouteCandidate> out = filter.affordable(all(), TEXT, snapshot(), 1000, 1000, Optional.empty());
        assertThat(out).extracting(RouteCandidate::model).containsExactly("premium", "mid", "cheap");
    }

    @Test
    void keepsAffordableAndOrdersCheapestFirst() {
        // 1000+1000 tokens: cheap=$0.002, mid=$0.02, premium=$0.20. Remaining $0.05 → cheap+mid.
        List<RouteCandidate> out = filter.affordable(
                all(), TEXT, snapshot(), 1000, 1000, Optional.of(new BigDecimal("0.05")));
        assertThat(out).extracting(RouteCandidate::model).containsExactly("cheap", "mid");
    }

    @Test
    void zeroRemainingKeepsOnlyFreeModels() {
        Map<String, RegistrySnapshot.ModelEntry> models = new java.util.HashMap<>();
        models.put("cheap", entry("cheap", "0.001", "0.001"));
        models.put("free", entry("free", "0", "0"));
        RegistrySnapshot snap = new RegistrySnapshot(1, models, Map.of(), List.of(), Map.of(), Map.of());
        List<RouteCandidate> out = filter.affordable(
                List.of(RouteCandidate.of("openai", "cheap"), RouteCandidate.of("openai", "free")),
                TEXT, snap, 1000, 1000, Optional.of(BigDecimal.ZERO));
        assertThat(out).extracting(RouteCandidate::model).containsExactly("free");
    }

    @Test
    void imageRequestUsesTheConservativeMultiplier() {
        // cheap text = $0.002; ×2.0 conservative = $0.004. Remaining $0.003 → text affords cheap, image doesn't.
        List<RouteCandidate> textOut = filter.affordable(
                List.of(RouteCandidate.of("openai", "cheap")), TEXT, snapshot(), 1000, 1000,
                Optional.of(new BigDecimal("0.003")));
        assertThat(textOut).extracting(RouteCandidate::model).containsExactly("cheap");

        List<RouteCandidate> imageOut = filter.affordable(
                List.of(RouteCandidate.of("openai", "cheap")), IMAGE, snapshot(), 1000, 1000,
                Optional.of(new BigDecimal("0.003")));
        assertThat(imageOut).as("image over-estimate ($0.004) exceeds $0.003").isEmpty();
    }

    @Test
    void estCostAndFilterAgreeOnTheSameNumber() {
        // The reserve uses estCost; the filter uses estCost — they must be the identical value.
        BigDecimal cost = filter.estCost("mid", TEXT, snapshot(), 1000, 1000);
        assertThat(cost).isEqualByComparingTo("0.02");
        // A remaining exactly equal to the cost keeps the model (≤, inclusive).
        assertThat(filter.affordable(List.of(RouteCandidate.of("openai", "mid")), TEXT, snapshot(),
                1000, 1000, Optional.of(cost))).hasSize(1);
    }

    @Test
    void unpricedModelIsAlwaysAffordable() {
        RegistrySnapshot snap = new RegistrySnapshot(1,
                Map.of("local", new RegistrySnapshot.ModelEntry("ollama", "local", null, null, 8000,
                        2048, Map.of(), null, null, List.of(), Lifecycle.ACTIVE, null, null, null,
                        CapabilityVector.NONE)),
                Map.of(), List.of(), Map.of(), Map.of());
        assertThat(filter.estCost("local", TEXT, snap, 1000, 1000)).isEqualByComparingTo("0");
        assertThat(filter.affordable(List.of(RouteCandidate.of("ollama", "local")), TEXT, snap,
                1000, 1000, Optional.of(BigDecimal.ZERO))).hasSize(1);
    }
}
