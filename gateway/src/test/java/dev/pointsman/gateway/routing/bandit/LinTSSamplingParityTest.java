package dev.pointsman.gateway.routing.bandit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.routing.bandit.LinTSSampling.Arm;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The R5 LinTS parity gate — a NEW sampler gets its OWN gate, never assumed covered by the
 * Thompson fixture (docs/project/research/bandit-routing-research.md §R5). The reference is
 * {@code /bandit/lints_parity_10k.json}: seeded selection counts from the ACTUAL Python
 * {@code LinTSSampler} under fixed published state (θ̂ + chol(A⁻¹)) over RAW contexts.
 * The JVM draws its own seeded 10k with ITS OWN feature build — so the d=5 vector lockstep is
 * proven implicitly — and must match by two-sample chi-squared (df = 2, α = 0.001).
 * Source-side drift: {@code test_lints_parity_fixture_drift.py} regenerates per policy run.
 */
class LinTSSamplingParityTest {

    private static final double CHI2_CRITICAL_DF2_A001 = 13.8155;

    @Test
    void tenThousandDrawsMatchThePythonLinTSSamplerByChiSquared() throws Exception {
        JsonNode fixture = new ObjectMapper().readTree(
                getClass().getResourceAsStream("/bandit/lints_parity_10k.json"));
        int draws = fixture.get("draws").asInt();
        double v = fixture.get("v").asDouble();

        List<String> arms = new ArrayList<>();
        Map<String, Arm> published = new HashMap<>();
        fixture.get("published").fields().forEachRemaining(e -> {
            arms.add(e.getKey());
            JsonNode theta = e.getValue().get("theta");
            JsonNode chol = e.getValue().get("chol");
            double[] t = new double[theta.size()];
            for (int i = 0; i < t.length; i++) {
                t[i] = theta.get(i).asDouble();
            }
            double[][] c = new double[chol.size()][];
            for (int i = 0; i < c.length; i++) {
                c[i] = new double[chol.get(i).size()];
                for (int j = 0; j < c[i].length; j++) {
                    c[i][j] = chol.get(i).get(j).asDouble();
                }
            }
            published.put(e.getKey(), new Arm(t, c));
        });

        // RAW contexts → the JVM's OWN feature build (the lockstep under test).
        List<double[]> contexts = new ArrayList<>();
        fixture.get("raw_contexts").forEach(ctx -> contexts.add(LinTSFeatures.vector(
                ctx.get("task_type").asText(), ctx.get("log_prompt_length").asDouble())));

        SplittableRandom rng = new SplittableRandom(20260705L);
        Map<String, Integer> jvmCounts = new HashMap<>();
        for (int i = 0; i < draws; i++) {
            String chosen = LinTSSampling.select(rng, arms, published,
                    contexts.get(i % contexts.size()), v);
            jvmCounts.merge(chosen, 1, Integer::sum);
        }

        double chi2 = 0.0;
        long jvmTotal = 0;
        for (String arm : arms) {
            double py = fixture.get("counts").get(arm).asLong();
            double jvm = jvmCounts.getOrDefault(arm, 0);
            jvmTotal += (long) jvm;
            if (py + jvm > 0) {
                chi2 += (py - jvm) * (py - jvm) / (py + jvm);
            }
        }
        assertThat(jvmTotal).isEqualTo(draws);
        System.out.printf("lints parity: chi2=%.4f (critical %.4f, df=%d) jvm=%s python=%s%n",
                chi2, CHI2_CRITICAL_DF2_A001, arms.size() - 1, jvmCounts, fixture.get("counts"));
        assertThat(chi2)
                .as("two-sample chi-squared: above critical = the JVM LinTS sampler (or its "
                        + "feature build) diverges from the Python reference")
                .isLessThan(CHI2_CRITICAL_DF2_A001);
    }

    @Test
    void coldStartSamplesFromThePriorAndStillSelects() {
        // No published state: θ̂=0, L=I → pure v·z noise — selection works, roughly uniform.
        SplittableRandom rng = new SplittableRandom(5L);
        double[] x = LinTSFeatures.vector("chat", 5.5);
        Map<String, Integer> counts = new HashMap<>();
        for (int i = 0; i < 3000; i++) {
            counts.merge(LinTSSampling.select(rng, List.of("a", "b", "c"), Map.of(), x, 0.5),
                    1, Integer::sum);
        }
        counts.values().forEach(n -> assertThat(n).isBetween(800, 1200));   // ≈ uniform thirds
    }
}
