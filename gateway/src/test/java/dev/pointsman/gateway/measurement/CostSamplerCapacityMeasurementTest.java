package dev.pointsman.gateway.measurement;

import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.quality.routing.QualityCostSelector;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.tenancy.PricingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.random.RandomGenerator;
import java.util.random.RandomGeneratorFactory;

/**
 * R2 (review 17 Oct 2026): what the cost sampler's bounded state costs at its declared caps, and what churn beyond them
 * costs. Fills the default caps (10,000 tenant-group scopes of 8 arms; 100,000 label scopes of 4 models), times choices
 * at that population, then creates 100,000 more scopes so eviction runs continuously, and prints one JSON document
 * (also written to {@code target/r2-cost-sampler.json}).
 *
 * <p>A measurement, not a test: it asserts nothing about speed (that would be a flake on shared hardware); the numbers
 * inform the stated bound. Heap figures are deltas of used heap after {@code System.gc()} - indicative, not exact.
 * Tagged {@code measurement}, so the estate excludes it; run with {@code -Pmeasurement}.
 */
@Tag("measurement")
class CostSamplerCapacityMeasurementTest {

    static final int ARMS = 8;

    final RandomGenerator rng = RandomGeneratorFactory.<RandomGenerator>of("L64X128MixRandom").create(17L);

    static long usedHeap() {
        for (int i = 0; i < 3; i++) {
            System.gc();
        }
        Runtime rt = Runtime.getRuntime();
        return rt.totalMemory() - rt.freeMemory();
    }

    static Map<String, Object> pct(long[] nanos) {
        long[] s = nanos.clone();
        Arrays.sort(s);
        Map<String, Object> m = new HashMap<>();
        m.put("n", s.length);
        m.put("p50_us", s[s.length / 2] / 1000.0);
        m.put("p99_us", s[(int) (s.length * 0.99)] / 1000.0);
        m.put("max_us", s[s.length - 1] / 1000.0);
        return m;
    }

    @Test
    void measureTheBoundedStateAtItsCapsAndUnderChurn() throws Exception {
        Map<String, PricingProperties.ModelRate> rates = new HashMap<>();
        for (int i = 0; i < ARMS; i++) {
            rates.put("m" + i, new PricingProperties.ModelRate(new BigDecimal("0.00" + (i + 1)), new BigDecimal("0.00" + (i + 2))));
        }
        ModelRegistry registry = TestRegistries.ofPricing(new PricingProperties(rates));
        RegistrySnapshot reg = registry.snapshot();
        List<RouteCandidate> group = new ArrayList<>();
        for (int i = 0; i < ARMS; i++) {
            group.add(RouteCandidate.of("p" + i, "m" + i));
        }
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        QualityCostSelector s = new QualityCostSelector(meters, () -> rng);
        Usage usage = new Usage(1000, 300, 1300);

        long heap0 = usedHeap();
        for (int t = 0; t < QualityCostSelector.DEFAULT_MAX_SCOPES; t++) {
            String scope = "group|tenant-" + t + "|g";
            s.chooseIn(scope, group, reg, 1000);
            s.servedIn(scope, group, group.get(t % ARMS), usage, reg, 1000);
        }
        long heapScopes = usedHeap() - heap0;

        long[] choose = new long[50_000];
        for (int i = 0; i < choose.length; i++) {
            String scope = "group|tenant-" + rng.nextInt(QualityCostSelector.DEFAULT_MAX_SCOPES) + "|g";
            long t0 = System.nanoTime();
            s.chooseIn(scope, group, reg, 1000);
            choose[i] = System.nanoTime() - t0;
        }
        long[] serve = new long[50_000];
        for (int i = 0; i < serve.length; i++) {
            String scope = "group|tenant-" + rng.nextInt(QualityCostSelector.DEFAULT_MAX_SCOPES) + "|g";
            long t0 = System.nanoTime();
            s.servedIn(scope, group, group.get(i % ARMS), usage, reg, 1000);
            serve[i] = System.nanoTime() - t0;
        }

        long[] churn = new long[100_000];
        for (int i = 0; i < churn.length; i++) {
            String scope = "group|new-tenant-" + i + "|g";
            long t0 = System.nanoTime();
            s.chooseIn(scope, group, reg, 1000);
            churn[i] = System.nanoTime() - t0;
        }
        long heapAfterChurn = usedHeap() - heap0;

        long heapL0 = usedHeap();
        QualityCostSelector labels = new QualityCostSelector(new SimpleMeterRegistry(), () -> rng);
        for (int o = 0; o < QualityCostSelector.DEFAULT_MAX_LABEL_SCOPES; o++) {
            UUID org = new UUID(0L, o);
            for (int m = 0; m < 4; m++) {
                labels.labelled(org, "p", "m" + m, (o + m) % 3 != 0);
            }
        }
        long heapLabels = usedHeap() - heapL0;
        // the selector must still be reachable when the heap is read, or the JIT may let it be collected first (the
        // first run reported 3.8 KB for 100,000 label scopes - a collected object, not a measurement)
        java.lang.ref.Reference.reachabilityFence(labels);
        long heapScopesNow = s.scopes().size();

        Map<String, Object> out = new HashMap<>();
        out.put("what", "R2 cost sampler at its default caps: 10,000 scopes x 8 arms; 100,000 label scopes x 4 models");
        out.put("cores", Runtime.getRuntime().availableProcessors());
        out.put("max_heap_bytes", Runtime.getRuntime().maxMemory());
        out.put("scopes_after_fill", s.scopes().size());
        out.put("heap_bytes_full_scopes", heapScopes);
        out.put("heap_bytes_per_scope", heapScopes / (double) QualityCostSelector.DEFAULT_MAX_SCOPES);
        out.put("choose_at_full_population", pct(choose));
        out.put("serve_at_full_population", pct(serve));
        out.put("new_scope_under_churn", pct(churn));
        out.put("scopes_after_churn", s.scopes().size());
        out.put("evictions", meters.counter("pointsman.cost_sampler.evictions", "what", "scope").count());
        out.put("heap_bytes_after_churn", heapAfterChurn);
        out.put("heap_bytes_full_label_scopes", heapLabels);
        out.put("heap_bytes_per_label_scope", heapLabels / (double) QualityCostSelector.DEFAULT_MAX_LABEL_SCOPES);
        out.put("label_scopes_held", labels.belowFloor(new UUID(0L, 1), "p", "m0", 0.8) ? "probe-excluded" : "probe-ok");
        out.put("scopes_still_held", heapScopesNow);
        String json = new com.fasterxml.jackson.databind.ObjectMapper().writerWithDefaultPrettyPrinter()
                .writeValueAsString(out);
        System.out.println("R2-COST-SAMPLER " + json);
        Files.writeString(Path.of("target", "r2-cost-sampler.json"), json);
    }
}
