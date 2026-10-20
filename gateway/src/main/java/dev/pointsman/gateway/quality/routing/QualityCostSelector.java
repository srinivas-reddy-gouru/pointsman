package dev.pointsman.gateway.quality.routing;

import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;

/**
 * {@code selection: cost}: inside a quality profile's QUALIFIED, already-filtered candidates, Thompson sampling on each
 * arm's OBSERVED cost of a completed call, started from the registry's declared prices.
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
 * <h2>The model, per scope and ARM</h2>
 * An arm is one deployment, {@code provider:model} (review 17 Oct 2026, F2): the same model behind two providers is two
 * arms with their own cost and reliability, and a failure on one never lowers the other. Prices are the model's
 * registry price; quality LABELS stay per model, because a qualification and a rating are about the model's answers.
 * <ul>
 *   <li>a cost MULTIPLIER {@code m = realised cost / list-price estimate}, log-normal: discounted count and the sums of
 *       {@code ln m} and {@code (ln m)^2}, with a prior {@code ln m ~ N(mu0, PRIOR_SD)} worth {@link #N0} observations,
 *       where {@code mu0} is the scope's pooled observed log-multiplier and 0 while nothing has been observed - on day one
 *       the sampler ranks exactly as the declared prices do, and a member without evidence of its own is later judged at
 *       its declared price times what the group's members actually cost (finding N1, 17 Oct 2026: with a fixed prior at
 *       "as declared", a member observed to cost a fifth of its estimate locked out every unobserved sibling);</li>
 *   <li>operational success (the call returned) as Beta, prior Beta(9, 1); a failed attempt is paid for again on the
 *       fallback, so the score is {@code m x estimate / success}.</li>
 * </ul>
 * The estimate for a request is {@code (prompt tokens x input + C0 x output) / 1000} at the registry's declared prices
 * ({@code C0} = 256 nominal completion tokens), and the realised cost is the registry's cache-aware price of the usage
 * the provider reported - so prompt-cache discounts and verbosity both show up as a multiplier. Every observation in a
 * scope discounts all of that scope's arms by {@link #GAMMA} (forgetting), so an arm whose cost or reliability changes
 * is re-ranked within a few hundred requests. There is no uniform exploration floor: exploration is the posterior's own
 * width, so an arm at twenty times the price is practically never tried.
 *
 * <h2>Free and unknown prices (review 17 Oct 2026, F3)</h2>
 * A DECLARED zero price is a price: the arm's estimate is 0 and it scores 0, whatever its success. A MISSING price is not
 * a price: the arm scores worst and is never treated as free. Neither has a multiplier to learn (there is no ratio to an
 * estimate of 0 or of nothing), so their observations record success and failure only; the same holds for an answer
 * whose realised cost is 0 on a priced arm. There is no positive price floor and no logarithm of 0. On an exact score
 * tie (two free arms, two unpriced arms) the higher posterior success wins, then candidate order - deterministic for a
 * given state. A free arm that fails is still protected by the router's health filter, breaker, cooldown and fallback
 * ladder, and among free arms its falling success loses the tie.
 *
 * <h2>Capacity (review 17 Oct 2026, R2)</h2>
 * State is bounded: at most {@code max-scopes} scopes (the least recently used scope is evicted beyond it, which
 * returns that scope to declared prices - the static rule - and is counted), at most {@code max-arms-per-scope} arms per
 * scope (an arm beyond it is ranked from the prior and its observations are dropped, counted), and at most
 * {@code max-label-scopes} label scopes (labels are never evicted, because forgetting a label could re-admit a model a
 * feedback floor excluded; a NEW label scope beyond the cap is refused, counted and warned once). The caps are soft
 * under concurrency by at most the number of concurrent creators.
 *
 * <p>State is in-process (one gateway instance, the release scope); a restart starts again from declared prices, which
 * is the static rule. Selection reads only this object and the request's registry snapshot - no I/O.
 *
 * <p>Two users, one implementation (16 Oct 2026): quality profiles with {@code selection: cost} (scope = organisation
 * and profile, candidates = the qualified set) and any {@code strategy: bandit} group with {@code objective: cost}
 * (scope = tenant and group, candidates = the group's filtered members). The class name predates the second user.
 */
public class QualityCostSelector {

    private static final Logger log = LoggerFactory.getLogger(QualityCostSelector.class);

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

    public static final int DEFAULT_MAX_SCOPES = 10_000;
    public static final int DEFAULT_MAX_ARMS_PER_SCOPE = 64;
    public static final int DEFAULT_MAX_LABEL_SCOPES = 100_000;

    /** What an arm's price is: declared and positive, declared zero, or not declared. */
    public static final String PRICE_DECLARED = "declared";
    public static final String PRICE_FREE = "free";
    public static final String PRICE_UNKNOWN = "unknown";

    /** Per (organisation, profile) label scope, per MODEL: discounted label successes and failures. */
    private final Map<String, Map<String, double[]>> labels = new ConcurrentHashMap<>();

    private final Map<String, Scope> state = new ConcurrentHashMap<>();
    private final MeterRegistry meters;
    private final Supplier<RandomGenerator> rng;
    private final int maxScopes;
    private final int maxArmsPerScope;
    private final int maxLabelScopes;
    private final AtomicLong tick = new AtomicLong();
    private final Object evictionLock = new Object();
    private final AtomicBoolean labelCapWarned = new AtomicBoolean();

    public QualityCostSelector(MeterRegistry meters, Supplier<RandomGenerator> rng) {
        this(meters, rng, DEFAULT_MAX_SCOPES, DEFAULT_MAX_ARMS_PER_SCOPE, DEFAULT_MAX_LABEL_SCOPES);
    }

    /** F3: this sampler's identity, minted when it is built. Its state is in-process, so a restart begins again from
     *  declared prices with counts at zero: a reader binds the counts to this id, never reading a reset as progress. */
    private final String instance = java.util.UUID.randomUUID().toString();

    /** F3: see {@link #instance}. */
    public String instance() {
        return instance;
    }

    public QualityCostSelector(MeterRegistry meters, Supplier<RandomGenerator> rng, int maxScopes, int maxArmsPerScope,
                               int maxLabelScopes) {
        if (maxScopes < 1 || maxArmsPerScope < 1 || maxLabelScopes < 1) {
            throw new IllegalArgumentException("cost sampler capacities must be at least 1 (scopes " + maxScopes
                    + ", arms per scope " + maxArmsPerScope + ", label scopes " + maxLabelScopes + ")");
        }
        this.meters = meters;
        this.rng = rng;
        this.maxScopes = maxScopes;
        this.maxArmsPerScope = maxArmsPerScope;
        this.maxLabelScopes = maxLabelScopes;
        if (meters != null) {
            Gauge.builder("pointsman.cost_sampler.scopes", state, Map::size).strongReference(true).register(meters);
            Gauge.builder("pointsman.cost_sampler.arms", this, QualityCostSelector::armCount).strongReference(true)
                    .register(meters);
            Gauge.builder("pointsman.cost_sampler.label_scopes", labels, Map::size).strongReference(true)
                    .register(meters);
        }
    }

    static final class Scope {
        final Map<String, Arm> arms = new ConcurrentHashMap<>();
        volatile long used;
    }

    static final class Arm {
        final String provider;
        final String model;
        double n;
        double sumLog;
        double sumLog2;
        double ok = 9.0;
        double bad = 1.0;
        /** The price class last seen for this arm's model (null until it is estimated). */
        volatile String price;
        /** F3 (closure batch, 18 Oct 2026): updates APPLIED to this arm, cumulative and never discounted - unlike
         *  {@code n}, which ages and may settle at a constant under steady traffic. Priced: a served answer with a
         *  realised-cost multiplier; reliability-only: a served answer with none (free, unpriced, no usage); failure:
         *  a failed attempt. They restart only with the sampler (see {@link #instance}) or an evicted arm. */
        long pricedUpdates;
        long reliabilityUpdates;
        long failureUpdates;

        Arm(String provider, String model) {
            this.provider = provider;
            this.model = model;
        }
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

    /**
     * The list-price estimate of one request on {@code model}: null when the model declares no price (UNKNOWN, never
     * free), 0 for a model whose declared rates are both zero (FREE), positive otherwise.
     */
    static Double estimate(RegistrySnapshot reg, String model, int promptTokens) {
        RegistrySnapshot.ModelEntry e = reg == null ? null : reg.entry(model);
        if (e == null || e.inputPer1k() == null || e.outputPer1k() == null) {
            return null;
        }
        double v = (Math.max(1, promptTokens) * e.inputPer1k().doubleValue() + C0 * e.outputPer1k().doubleValue()) / 1000.0;
        return v >= 0 && Double.isFinite(v) ? v : null;
    }

    static String priceOf(Double estimate) {
        return estimate == null ? PRICE_UNKNOWN : estimate == 0.0 ? PRICE_FREE : PRICE_DECLARED;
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

    public void served(UUID org, String profileId, List<RouteCandidate> group, RouteCandidate arm, Usage usage,
                       RegistrySnapshot reg, int promptTokensAtDecision) {
        servedIn(key(org, profileId), group, arm, usage, reg, promptTokensAtDecision);
    }

    public void labelled(UUID org, String profileId, String model, boolean success) {
        if (profileId != null) {
            labelledIn(key(org, profileId), model, success);
        }
    }

    public boolean belowFloor(UUID org, String profileId, String model, double floor) {
        return belowFloorIn(key(org, profileId), model, floor);
    }

    public void failed(UUID org, String profileId, List<RouteCandidate> group, RouteCandidate arm) {
        failedIn(key(org, profileId), group, arm);
    }

    // ── the scope surface: any caller-defined scope (a bandit group: group|tenant|name) ───────

    /**
     * The candidate with the lowest SAMPLED expected cost per completed call: a declared-free arm scores 0, an unpriced
     * arm scores worst (never as free); an exact tie goes to the higher posterior success, then to candidate order.
     */
    public RouteCandidate chooseIn(String scope, List<RouteCandidate> eligible, RegistrySnapshot reg, int promptTokens) {
        return chooseIn(scope, eligible, reg, promptTokens, null);
    }

    /**
     * As {@link #chooseIn(String, List, RegistrySnapshot, int)}, first removing every candidate whose quality
     * LABELS show it below {@code feedbackFloor}: at least {@link #MIN_LABELS} (discounted) labels and a Wilson 95%
     * upper bound on its labelled accuracy under the floor. Labels can only remove a qualified model, never add one.
     * Null when every candidate was removed. (The quality strategy applies the floor in the request's boundary
     * instead, so every path honours it; this overload remains for callers that choose without one.)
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
        Scope s = scope(scope);
        double prior = pooledPrior(s);
        RandomGenerator r = rng.get();
        RouteCandidate best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        double bestSuccess = -1;
        for (RouteCandidate c : eligible) {
            Double est = estimate(reg, c.model(), promptTokens);
            Arm a = armForChoice(s, c);
            double score;
            double success;
            synchronized (a) {
                a.price = priceOf(est);
                success = a.ok / (a.ok + a.bad);
                if (est == null) {
                    score = Double.POSITIVE_INFINITY;
                } else if (est == 0.0) {
                    score = 0.0;
                } else {
                    Posterior post = posterior(a, prior);
                    double mu = post.meanLog() + r.nextGaussian() * Math.sqrt(post.varLog() / post.nEff());
                    double m = Math.exp(mu + post.varLog() / 2.0);
                    double p = beta(r, a.ok, a.bad);
                    score = m * est / Math.max(p, 1e-3);
                }
            }
            if (best == null || score < bestScore || (score == bestScore && success > bestSuccess)) {
                best = c;
                bestScore = score;
                bestSuccess = success;
            }
        }
        return best;
    }

    /**
     * The prior centre for {@code ln m} in this scope (finding N1, 17 Oct 2026): the scope's pooled observed log-multiplier,
     * or 0 ("as declared") while no member has a cost observation. An arm with little or no evidence of its own is thus
     * judged at its declared price times what this group's members actually cost relative to theirs - not at its declared
     * price against observed members whose bills came in far below theirs, which starved it (an unobserved deployment of
     * the same model, or a cheaper member added later, was practically never tried). Day one is unchanged.
     */
    /**
     * The posterior of an arm's {@code ln m} under the scope's pooled prior - THE statistics, shared by selection and
     * every read (finding CS, 17 Oct 2026: the read used to drop the pooled prior and showed 1.00x for an arm selection
     * judged at the group's multiplier). Caller holds the arm's lock.
     */
    record Posterior(double nEff, double meanLog, double varLog) { }

    private static Posterior posterior(Arm a, double prior) {
        double nEff = a.n + N0;
        double mean = (a.sumLog + N0 * prior) / nEff;
        double var = Math.max(1e-6, (a.sumLog2 + N0 * (PRIOR_SD * PRIOR_SD + prior * prior)) / nEff - mean * mean);
        return new Posterior(nEff, mean, var);
    }

    private static double pooledPrior(Scope s) {
        double n = 0;
        double sum = 0;
        for (Arm a : s.arms.values()) {
            synchronized (a) {
                n += a.n;
                sum += a.sumLog;
            }
        }
        return n > 1e-9 ? sum / n : 0.0;
    }

    /**
     * A served answer on {@code arm}: its realised cost (registry, cache-aware) against the decision's estimate, and one
     * success. A free or unpriced arm, missing usage, or a realised cost of 0 records the success only.
     */
    public void servedIn(String scope, List<RouteCandidate> group, RouteCandidate arm, Usage usage, RegistrySnapshot reg,
                         int promptTokensAtDecision) {
        if (arm == null || scope == null) {
            return;
        }
        Scope s = scope(scope);
        discount(s, group);
        Arm a = armForObservation(s, arm);
        if (a == null) {
            return;
        }
        Double est = estimate(reg, arm.model(), promptTokensAtDecision);
        double lm = multiplier(reg, arm.model(), usage, est);
        synchronized (a) {
            a.price = priceOf(est);
            if (!Double.isNaN(lm)) {
                a.n += 1;
                a.sumLog += lm;
                a.sumLog2 += lm * lm;
                a.pricedUpdates++;
            } else {
                a.reliabilityUpdates++;
            }
            a.ok += 1;
        }
        count(Double.isNaN(lm) ? "served_reliability_only" : "served");
    }

    /**
     * An OBSERVATION from outside the scope's own decisions (a direct request that named the arm's model): its realised
     * cost enters the arm's estimate, but nothing else in the scope is discounted, because no choice among the scope's
     * members was made.
     */
    public void observedIn(String scope, RouteCandidate arm, Usage usage, RegistrySnapshot reg, int promptTokensAtDecision) {
        if (arm == null || scope == null) {
            return;
        }
        Arm a = armForObservation(scope(scope), arm);
        if (a == null) {
            return;
        }
        Double est = estimate(reg, arm.model(), promptTokensAtDecision);
        double lm = multiplier(reg, arm.model(), usage, est);
        synchronized (a) {
            a.price = priceOf(est);
            a.n = GAMMA * a.n;
            a.sumLog = GAMMA * a.sumLog;
            a.sumLog2 = GAMMA * a.sumLog2;
            if (!Double.isNaN(lm)) {
                a.n += 1;
                a.sumLog += lm;
                a.sumLog2 += lm * lm;
                a.pricedUpdates++;
            } else {
                a.reliabilityUpdates++;
            }
            a.ok = 1.0 + GAMMA * (a.ok - 1.0) + 1;
            a.bad = 1.0 + GAMMA * (a.bad - 1.0);
        }
        count(Double.isNaN(lm) ? "observed_direct_reliability_only" : "observed_direct");
    }

    /** A failed attempt observed outside the scope's own decisions: the arm's success estimate falls, nothing else. */
    public void failedObservedIn(String scope, RouteCandidate arm) {
        if (arm == null || scope == null) {
            return;
        }
        Arm a = armForObservation(scope(scope), arm);
        if (a == null) {
            return;
        }
        synchronized (a) {
            a.ok = 1.0 + GAMMA * (a.ok - 1.0);
            a.bad = 1.0 + GAMMA * (a.bad - 1.0) + 1;
            a.failureUpdates++;
        }
        count("observed_direct_failure");
    }

    /** A failed attempt on {@code arm} (the ladder moved on): its success estimate falls. */
    public void failedIn(String scope, List<RouteCandidate> group, RouteCandidate arm) {
        if (arm == null || scope == null) {
            return;
        }
        Scope s = scope(scope);
        discount(s, group);
        Arm a = armForObservation(s, arm);
        if (a == null) {
            return;
        }
        synchronized (a) {
            a.bad += 1;
            a.failureUpdates++;
        }
        count("failed");
    }

    /**
     * {@code ln(realised / estimate)}, or NaN when there is no ratio to learn: no usage, a usage that is not a trusted
     * provider report (AO-R1: an untrusted booking or a gateway estimate is a charge, never a measured cost - the same
     * rule the policy-service reward applies, {@link dev.pointsman.gateway.tenancy.UsageCosts#costEvidenceProblem}), an
     * unknown or zero estimate, or a realised cost that is not positive. Never the logarithm of 0 and never a fabricated
     * floor. A NaN observation still counts the completion (reliability), and aging applies to it as to any other.
     */
    private static double multiplier(RegistrySnapshot reg, String model, Usage usage, Double est) {
        if (usage == null || est == null || est <= 0.0
                || dev.pointsman.gateway.tenancy.UsageCosts.costEvidenceProblem(usage) != null) {
            return Double.NaN;
        }
        BigDecimal realised = realisedCost(reg, model, usage);
        if (realised == null || realised.signum() <= 0) {
            return Double.NaN;
        }
        double lm = Math.log(realised.doubleValue() / est);
        return Double.isFinite(lm) ? lm : Double.NaN;
    }

    /** A quality label for an answer {@code model} served under this profile (first revision only). */
    public void labelledIn(String scope, String model, boolean success) {
        if (model == null || scope == null) {
            return;
        }
        Map<String, double[]> m = labels.get(scope);
        if (m == null) {
            if (labels.size() >= maxLabelScopes) {
                count("label_scope_refused");
                if (labelCapWarned.compareAndSet(false, true)) {
                    log.warn("[cost-sampler] label scopes at their cap ({}): labels for a NEW organisation and profile "
                            + "are not recorded, so no feedback floor can exclude a model there (existing scopes are kept; "
                            + "counted as pointsman.quality.cost_selector.observations, kind label_scope_refused)",
                            maxLabelScopes);
                }
                return;
            }
            m = labels.computeIfAbsent(scope, k -> new ConcurrentHashMap<>());
        }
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

    // ── state and capacity ────────────────────────────────────────────────────────────────────

    /** The scope's state, created (and the least recently used scopes evicted beyond the cap) on first use. */
    private Scope scope(String key) {
        Scope s = state.get(key);
        if (s == null) {
            s = state.computeIfAbsent(key, k -> new Scope());
            s.used = tick.incrementAndGet();
            if (state.size() > maxScopes) {
                evict(key);
            }
        } else {
            s.used = tick.incrementAndGet();
        }
        return s;
    }

    /** Beyond the cap: drop the least recently used scopes (about 1% of the cap at once), never {@code keep}. */
    private void evict(String keep) {
        synchronized (evictionLock) {
            int over = state.size() - maxScopes;
            if (over <= 0) {
                return;
            }
            int drop = over + Math.max(0, maxScopes / 100 - 1);
            List<Map.Entry<String, Scope>> oldest = new ArrayList<>(state.entrySet());
            oldest.sort(Comparator.comparingLong(e -> e.getValue().used));
            int dropped = 0;
            for (Map.Entry<String, Scope> e : oldest) {
                if (dropped >= drop) {
                    break;
                }
                if (!e.getKey().equals(keep) && state.remove(e.getKey(), e.getValue())) {
                    dropped++;
                }
            }
            if (meters != null && dropped > 0) {
                meters.counter("pointsman.cost_sampler.evictions", "what", "scope").increment(dropped);
            }
        }
    }

    /** The arm to rank: the stored one, a new stored one under the cap, else a transient prior (ranked, not kept). */
    private Arm armForChoice(Scope s, RouteCandidate c) {
        Arm a = armForObservation(s, c);
        return a != null ? a : new Arm(c.providerName(), c.model());
    }

    /** The stored arm, or a new one under the cap; null at the cap (the observation is dropped and counted). */
    private Arm armForObservation(Scope s, RouteCandidate c) {
        Arm a = s.arms.get(c.id());
        if (a != null) {
            return a;
        }
        if (s.arms.size() >= maxArmsPerScope) {
            count("arm_cap");
            return null;
        }
        return s.arms.computeIfAbsent(c.id(), k -> new Arm(c.providerName(), c.model()));
    }

    private void discount(Scope s, List<RouteCandidate> group) {
        if (group == null) {
            return;
        }
        for (RouteCandidate c : group) {
            Arm a = armForObservation(s, c);
            if (a == null) {
                continue;
            }
            synchronized (a) {
                a.n *= GAMMA;
                a.sumLog *= GAMMA;
                a.sumLog2 *= GAMMA;
                a.ok = 1.0 + GAMMA * (a.ok - 1.0);
                a.bad = 1.0 + GAMMA * (a.bad - 1.0);
            }
        }
    }

    private double armCount() {
        long n = 0;
        for (Scope s : state.values()) {
            n += s.arms.size();
        }
        return n;
    }

    // ── reads ─────────────────────────────────────────────────────────────────────────────────

    /** The state of one key, for tests and the decision record: arm id -> {n, mean ln m, success mean}. */
    public Map<String, double[]> snapshot(UUID org, String profileId) {
        return snapshotOf(key(org, profileId));
    }

    /** The state of one scope: arm id ({@code provider:model}) -> {n, posterior mean of ln m (the centre selection draws
     *  around, pooled prior included), success mean}. */
    public Map<String, double[]> snapshotOf(String scope) {
        Map<String, double[]> out = new HashMap<>();
        Scope s = state.get(scope);
        if (s == null) {
            return out;
        }
        double prior = pooledPrior(s);
        s.arms.forEach((id, a) -> {
            synchronized (a) {
                out.put(id, new double[] {a.n, posterior(a, prior).meanLog(), a.ok / (a.ok + a.bad)});
            }
        });
        return out;
    }

    /** The scope's pooled prior multiplier: what an arm with no evidence of its own is judged at (1.0 on day one). */
    public double priorCostVsDeclared(String scope) {
        Scope s = state.get(scope);
        return s == null ? 1.0 : Math.exp(pooledPrior(s));
    }

    /**
     * One arm as the cost-state read shows it.
     *
     * @param costVsDeclared the multiplier on the declared-price estimate at the CENTRE selection draws around:
     *                       {@code exp} of the posterior mean of {@code ln m} under the scope's pooled prior - the same
     *                       statistic selection uses, so an arm with no evidence of its own reads at the group's pooled
     *                       multiplier, not 1.0 (1.0 = as declared, which is day one). Selection scores the lognormal mean,
     *                       {@code exp(var/2)} above this, a factor that is equal for members with equal evidence. Null
     *                       for a free or unpriced arm, which has no multiplier
     * @param price          {@link #PRICE_DECLARED}, {@link #PRICE_FREE}, {@link #PRICE_UNKNOWN}, or null before the
     *                       arm was first priced
     */
    public record ArmView(String provider, String model, double observations, Double costVsDeclared, double completed,
                          String price, long pricedUpdates, long reliabilityUpdates, long failureUpdates) { }

    /** The arms of one scope, ordered by provider then model. */
    public List<ArmView> arms(String scope) {
        Scope s = state.get(scope);
        if (s == null) {
            return List.of();
        }
        List<ArmView> out = new ArrayList<>();
        double prior = pooledPrior(s);
        s.arms.values().forEach(a -> {
            synchronized (a) {
                boolean multiplier = a.price == null || PRICE_DECLARED.equals(a.price);
                out.add(new ArmView(a.provider, a.model, a.n,
                        multiplier ? Math.exp(posterior(a, prior).meanLog()) : null, a.ok / (a.ok + a.bad), a.price,
                        a.pricedUpdates, a.reliabilityUpdates, a.failureUpdates));
            }
        });
        out.sort(Comparator.comparing(ArmView::provider).thenComparing(ArmView::model));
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
