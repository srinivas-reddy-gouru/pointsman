package dev.pointsman.gateway.quality.routing;

import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import io.micrometer.core.instrument.MeterRegistry;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;

/**
 * {@code selection: cost}: inside a quality profile's QUALIFIED, already-filtered candidates, Thompson sampling on each
 * model's OBSERVED cost of a completed call, started from the registry's declared prices.
 *
 * <h2>Why a separate sampler</h2>
 * The blended bandit reward (latency, length, cost RELATIVE to the other candidates, a uniform exploration floor) is a
 * poor cost optimiser: replayed over a measured real-provider table it cost 1.9x a static "cheapest qualified" rule.
 * This sampler optimises one thing - expected cost per completed call - and is otherwise inert: quality is the
 * qualification's job (only qualified models are ever offered to it) and latency is the qualification's latency gate
 * ({@code latency.max_ms}). Design and development replay: adaptive-q1 {@code cost/STAGE0-FINDINGS.md}.
 *
 * <p>"Completed" means the provider returned an answer, NOT that the answer was correct: this sampler consumes no
 * quality labels at all. Correctness is decided once, offline, by qualification; a qualified model that later gets
 * worse is not detected here (live cost run, 16 Oct 2026: zero labels consumed during evaluation).
 *
 * <h2>The model, per (organisation, profile, candidate model)</h2>
 * <ul>
 *   <li>a cost MULTIPLIER {@code m = realised cost / list-price estimate}, log-normal: discounted count and the sums of
 *       {@code ln m} and {@code (ln m)^2}, with a prior {@code ln m ~ N(0, PRIOR_SD)} worth {@link #N0} observations - on
 *       day one the sampler ranks exactly as the declared prices do;</li>
 *   <li>operational success (the call returned) as Beta, prior Beta(9, 1); a failed attempt is paid for again on the
 *       fallback, so the score is {@code m x estimate / success}.</li>
 * </ul>
 * The estimate for a request is {@code (prompt tokens x input + C0 x output) / 1000} at the registry's declared prices
 * ({@code C0} = 256 nominal completion tokens), and the realised cost is the registry's cache-aware price of the usage
 * the provider reported - so prompt-cache discounts and verbosity both show up as a multiplier. Every observation in a
 * key discounts all of that key's models by {@link #GAMMA} (forgetting), so a model whose cost or reliability changes
 * is re-ranked within a few hundred requests. There is no uniform exploration floor: exploration is the posterior's own
 * width, so a model at twenty times the price is practically never tried.
 *
 * <p>State is in-process (one gateway instance, the release scope); a restart starts again from declared prices, which
 * is the static rule. Selection reads only this object and the request's registry snapshot - no I/O.
 *
 * <p>Two users, one implementation (16 Oct 2026): quality profiles with {@code selection: cost} (scope = organisation
 * and profile, candidates = the qualified set) and any {@code strategy: bandit} group with {@code objective: cost}
 * (scope = tenant and group, candidates = the group's filtered members). The class name predates the second user.
 */
public class QualityCostSelector {

    public static final double GAMMA = 0.995;
    public static final double N0 = 3.0;
    public static final double PRIOR_SD = 0.7;
    public static final int C0 = 256;
    /**
     * Labels age mainly with the model's OWN new labels (x0.95 each: a ~20-label memory per model) and slowly with
     * other models' labels (x0.995 each), so an excluded model - which gets no traffic and so no labels - is probed
     * again after ~30 labels on the others. (Until 16 Oct 2026 every label discounted every model by 0.97, a ~33-label
     * memory for the whole profile: with five evenly labelled models none could ever reach MIN_LABELS.)
     */
    public static final double LABEL_GAMMA_OWN = 0.95;
    public static final double LABEL_GAMMA_OTHER = 0.995;
    /** A model is judged on its labels only once it has at least this many (discounted). */
    public static final double MIN_LABELS = 8.0;

    /** Per (organisation, profile, model): discounted label successes and failures. */
    private final Map<String, Map<String, double[]>> labels = new ConcurrentHashMap<>();

    private final Map<String, Map<String, Arm>> state = new ConcurrentHashMap<>();
    private final MeterRegistry meters;
    private final Supplier<RandomGenerator> rng;

    public QualityCostSelector(MeterRegistry meters, Supplier<RandomGenerator> rng) {
        this.meters = meters;
        this.rng = rng;
    }

    static final class Arm {
        double n;
        double sumLog;
        double sumLog2;
        double ok = 9.0;
        double bad = 1.0;
    }

    public static String key(UUID org, String profileId) {
        return (org == null ? "-" : org.toString()) + "|" + profileId;
    }

    /**
     * What a state key names (16 Oct 2026), parsed beside the two builders of keys - {@link #key} for a quality profile and
     * {@code CostObjectiveScope.scopeOf} for a bandit group - so the reading cannot drift from the writing.
     *
     * @param kind   {@code group} (a strategy: bandit, objective: cost group) or {@code profile} (a quality profile)
     * @param tenant the tenant the state belongs to; null for a profile that serves every organisation
     * @param name   the group or the profile id
     */
    public record ScopeName(String kind, String tenant, String name) { }

    public static ScopeName describe(String scope) {
        if (scope.startsWith("group|")) {
            int i = scope.indexOf('|', 6);
            return i < 0 ? new ScopeName("group", null, scope.substring(6))
                    : new ScopeName("group", scope.substring(6, i), scope.substring(i + 1));
        }
        int i = scope.indexOf('|');
        String org = i < 0 ? "-" : scope.substring(0, i);
        return new ScopeName("profile", "-".equals(org) ? null : org, i < 0 ? scope : scope.substring(i + 1));
    }

    /** Every state key this instance holds, in key order (the cost-state read). */
    public List<String> scopes() {
        return state.keySet().stream().sorted().toList();
    }

    /** The list-price estimate of one request on {@code model}; null when the model declares no price. */
    static Double estimate(RegistrySnapshot reg, String model, int promptTokens) {
        RegistrySnapshot.ModelEntry e = reg.entry(model);
        if (e == null || e.inputPer1k() == null || e.outputPer1k() == null) {
            return null;
        }
        double v = (Math.max(1, promptTokens) * e.inputPer1k().doubleValue() + C0 * e.outputPer1k().doubleValue()) / 1000.0;
        return v > 0 ? v : null;
    }

    // ── the quality-profile surface: scope = organisation and profile ─────────────────────────

    public RouteCandidate choose(UUID org, String profileId, List<RouteCandidate> eligible, RegistrySnapshot reg,
                                 int promptTokens) {
        return chooseIn(key(org, profileId), eligible, reg, promptTokens, null);
    }

    public RouteCandidate choose(UUID org, String profileId, List<RouteCandidate> eligible, RegistrySnapshot reg,
                                 int promptTokens, Double feedbackFloor) {
        return chooseIn(key(org, profileId), eligible, reg, promptTokens, feedbackFloor);
    }

    public void served(UUID org, String profileId, List<String> group, String model, Usage usage, RegistrySnapshot reg,
                       int promptTokensAtDecision) {
        servedIn(key(org, profileId), group, model, usage, reg, promptTokensAtDecision);
    }

    public void labelled(UUID org, String profileId, String model, boolean success) {
        if (profileId != null) {
            labelledIn(key(org, profileId), model, success);
        }
    }

    public boolean belowFloor(UUID org, String profileId, String model, double floor) {
        return belowFloorIn(key(org, profileId), model, floor);
    }

    public void failed(UUID org, String profileId, List<String> group, String model) {
        failedIn(key(org, profileId), group, model);
    }

    // ── the scope surface: any caller-defined scope (a bandit group: group|tenant|name) ───────

    /**
     * The candidate with the lowest SAMPLED expected cost per completed call. A model without a declared price ranks
     * last (never as free); ties keep candidate order.
     */
    public RouteCandidate chooseIn(String scope, List<RouteCandidate> eligible, RegistrySnapshot reg, int promptTokens) {
        return chooseIn(scope, eligible, reg, promptTokens, null);
    }

    /**
     * As {@link #chooseIn(String, List, RegistrySnapshot, int)}, first removing every candidate whose quality
     * LABELS show it below {@code feedbackFloor}: at least {@link #MIN_LABELS} (discounted) labels and a Wilson 95%
     * upper bound on its labelled accuracy under the floor. Labels can only remove a qualified model, never add one.
     * Null when every candidate was removed - the caller then serves the declared baseline. A removed model comes back
     * on its own: other models' labels discount its counts until it no longer has {@link #MIN_LABELS}, and it is probed
     * again.
     */
    public RouteCandidate chooseIn(String scope, List<RouteCandidate> eligible, RegistrySnapshot reg, int promptTokens,
                                   Double feedbackFloor) {
        if (feedbackFloor != null) {
            List<RouteCandidate> kept = eligible.stream()
                    .filter(c -> !belowFloorIn(scope, c.model(), feedbackFloor)).toList();
            if (kept.size() < eligible.size()) {
                count("label_excluded", eligible.size() - kept.size());
            }
            if (kept.isEmpty()) {
                return null;
            }
            eligible = kept;
        }
        Map<String, Arm> arms = state.computeIfAbsent(scope, k -> new ConcurrentHashMap<>());
        RandomGenerator r = rng.get();
        RouteCandidate best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        for (RouteCandidate c : eligible) {
            Double est = estimate(reg, c.model(), promptTokens);
            double score;
            if (est == null) {
                score = Double.MAX_VALUE;
            } else {
                Arm a = arms.computeIfAbsent(c.model(), m -> new Arm());
                double m;
                double p;
                synchronized (a) {
                    double nEff = a.n + N0;
                    double mean = a.sumLog / nEff;
                    double var = Math.max(1e-6, (a.sumLog2 + N0 * PRIOR_SD * PRIOR_SD) / nEff - mean * mean);
                    double mu = mean + r.nextGaussian() * Math.sqrt(var / nEff);
                    m = Math.exp(mu + var / 2.0);
                    p = beta(r, a.ok, a.bad);
                }
                score = m * est / Math.max(p, 1e-3);
            }
            if (best == null || score < bestScore) {
                best = c;
                bestScore = score;
            }
        }
        return best;
    }

    /** A served answer on {@code model}: its realised cost (registry, cache-aware) against the decision's estimate. */
    public void servedIn(String scope, List<String> group, String model, Usage usage, RegistrySnapshot reg,
                         int promptTokensAtDecision) {
        Double est = estimate(reg, model, promptTokensAtDecision);
        if (est == null || usage == null) {
            return;
        }
        double realised = realisedCost(reg, model, usage).doubleValue();
        Map<String, Arm> arms = state.computeIfAbsent(scope, k -> new ConcurrentHashMap<>());
        discount(arms, group);
        Arm a = arms.computeIfAbsent(model, m -> new Arm());
        double lm = Math.log(Math.max(realised, 1e-9) / est);
        synchronized (a) {
            a.n += 1;
            a.sumLog += lm;
            a.sumLog2 += lm * lm;
            a.ok += 1;
        }
        count("served");
    }

    /**
     * An OBSERVATION from outside the scope's own decisions (a direct request that named {@code model}): its realised cost
     * enters the model's estimate, but nothing else in the scope is discounted, because no choice among the scope's
     * members was made.
     */
    public void observedIn(String scope, String model, Usage usage, RegistrySnapshot reg, int promptTokensAtDecision) {
        Double est = estimate(reg, model, promptTokensAtDecision);
        if (est == null || usage == null) {
            return;
        }
        double realised = realisedCost(reg, model, usage).doubleValue();
        Arm a = state.computeIfAbsent(scope, k -> new ConcurrentHashMap<>()).computeIfAbsent(model, m -> new Arm());
        double lm = Math.log(Math.max(realised, 1e-9) / est);
        synchronized (a) {
            a.n = GAMMA * a.n + 1;
            a.sumLog = GAMMA * a.sumLog + lm;
            a.sumLog2 = GAMMA * a.sumLog2 + lm * lm;
            a.ok = 1.0 + GAMMA * (a.ok - 1.0) + 1;
            a.bad = 1.0 + GAMMA * (a.bad - 1.0);
        }
        count("observed_direct");
    }

    /** A failed attempt observed outside the scope's own decisions: the model's success estimate falls, nothing else. */
    public void failedObservedIn(String scope, String model) {
        Arm a = state.computeIfAbsent(scope, k -> new ConcurrentHashMap<>()).computeIfAbsent(model, m -> new Arm());
        synchronized (a) {
            a.ok = 1.0 + GAMMA * (a.ok - 1.0);
            a.bad = 1.0 + GAMMA * (a.bad - 1.0) + 1;
        }
        count("observed_direct_failure");
    }

    /** A quality label for an answer {@code model} served under this profile (first revision only). */
    public void labelledIn(String scope, String model, boolean success) {
        if (model == null || scope == null) {
            return;
        }
        Map<String, double[]> m = labels.computeIfAbsent(scope, k -> new ConcurrentHashMap<>());
        synchronized (m) {
            for (Map.Entry<String, double[]> e : m.entrySet()) {
                double g = e.getKey().equals(model) ? LABEL_GAMMA_OWN : LABEL_GAMMA_OTHER;
                e.getValue()[0] *= g;
                e.getValue()[1] *= g;
            }
            double[] c = m.computeIfAbsent(model, x -> new double[2]);
            c[success ? 0 : 1] += 1.0;
        }
        count(success ? "label_success" : "label_failure");
    }

    /** True when {@code model}'s labels put it below {@code floor} with confidence (Wilson 95% upper bound). */
    public boolean belowFloorIn(String scope, String model, double floor) {
        Map<String, double[]> m = labels.get(scope);
        if (m == null) {
            return false;
        }
        double s;
        double n;
        synchronized (m) {
            double[] c = m.get(model);
            if (c == null) {
                return false;
            }
            s = c[0];
            n = c[0] + c[1];
        }
        if (n < MIN_LABELS) {
            return false;
        }
        double p = s / n;
        double z = 1.6448536;
        double upper = (p + z * z / (2 * n) + z * Math.sqrt(p * (1 - p) / n + z * z / (4 * n * n))) / (1 + z * z / n);
        return upper < floor;
    }

    /** A failed attempt on {@code model} (the ladder moved on): its success estimate falls. */
    public void failedIn(String scope, List<String> group, String model) {
        Map<String, Arm> arms = state.computeIfAbsent(scope, k -> new ConcurrentHashMap<>());
        discount(arms, group);
        Arm a = arms.computeIfAbsent(model, m -> new Arm());
        synchronized (a) {
            a.bad += 1;
        }
        count("failed");
    }

    static BigDecimal realisedCost(RegistrySnapshot reg, String model, Usage u) {
        if (u.uncachedPromptTokens() != null || u.cacheReadTokens() != null || u.cacheWriteTokens() != null) {
            int read = u.cacheReadTokens() == null ? 0 : u.cacheReadTokens();
            int write = u.cacheWriteTokens() == null ? 0 : u.cacheWriteTokens();
            int uncached = u.uncachedPromptTokens() != null ? u.uncachedPromptTokens()
                    : Math.max(0, u.promptTokens() - read - write);
            return reg.cost(model, uncached, read, write, u.completionTokens());
        }
        return reg.cost(model, u.promptTokens(), u.completionTokens());
    }

    private static void discount(Map<String, Arm> arms, List<String> group) {
        for (String model : group) {
            Arm a = arms.computeIfAbsent(model, m -> new Arm());
            synchronized (a) {
                a.n *= GAMMA;
                a.sumLog *= GAMMA;
                a.sumLog2 *= GAMMA;
                a.ok = 1.0 + GAMMA * (a.ok - 1.0);
                a.bad = 1.0 + GAMMA * (a.bad - 1.0);
            }
        }
    }

    /** The state of one key, for tests and the decision record: model -> {n, mean ln m, success mean}. */
    public Map<String, double[]> snapshot(UUID org, String profileId) {
        return snapshotOf(key(org, profileId));
    }

    /** The state of one scope: model -> {n, mean ln m, success mean}. */
    public Map<String, double[]> snapshotOf(String scope) {
        Map<String, double[]> out = new HashMap<>();
        state.getOrDefault(scope, Map.of()).forEach((model, a) -> {
            synchronized (a) {
                double nEff = a.n + N0;
                out.put(model, new double[] {a.n, a.sumLog / nEff, a.ok / (a.ok + a.bad)});
            }
        });
        return out;
    }

    private void count(String what) {
        count(what, 1);
    }

    private void count(String what, int n) {
        if (meters != null) {
            meters.counter("pointsman.quality.cost_selector.observations", "kind", what).increment(n);
        }
    }

    /** Beta(a, b) as X/(X+Y), X~Gamma(a), Y~Gamma(b) (Marsaglia-Tsang; a, b >= 1 here). */
    static double beta(RandomGenerator r, double a, double b) {
        double x = gamma(r, a);
        double y = gamma(r, b);
        return x / (x + y);
    }

    private static double gamma(RandomGenerator r, double shape) {
        double d = shape - 1.0 / 3.0;
        double c = 1.0 / Math.sqrt(9.0 * d);
        while (true) {
            double z = r.nextGaussian();
            double v = 1.0 + c * z;
            if (v <= 0) continue;
            v = v * v * v;
            double u = r.nextDouble();
            if (u < 1.0 - 0.0331 * z * z * z * z || Math.log(u) < 0.5 * z * z + d * (1.0 - v + Math.log(v))) {
                return d * v;
            }
        }
    }
}
