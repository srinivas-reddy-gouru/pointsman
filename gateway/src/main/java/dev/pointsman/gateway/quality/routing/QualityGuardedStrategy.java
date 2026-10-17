package dev.pointsman.gateway.quality.routing;

import dev.pointsman.gateway.exception.QualityPolicyUnavailableException;
import dev.pointsman.gateway.quality.EvidenceKeys;
import dev.pointsman.gateway.quality.policy.QualityPolicySnapshot;
import dev.pointsman.gateway.quality.policy.RegistryDigests;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.strategy.ConstrainingStrategy;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.routing.strategy.RoutingContext;
import dev.pointsman.gateway.routing.strategy.RoutingDecision;
import dev.pointsman.gateway.routing.strategy.RoutingStrategies;
import io.micrometer.core.instrument.MeterRegistry;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;

/**
 * {@code quality-guarded}: choose economically ONLY inside the set of models qualified for the request's task
 * profile, and otherwise serve the operator's declared baseline - or refuse. Opt-in per group, behind
 * {@code pointsman.quality.enabled}.
 *
 * <h2>Selection (all local)</h2>
 * <ol>
 *   <li>Read the in-memory {@link QualityPolicySnapshot}. Never loaded: refuse ({@code policy_absent}).</li>
 *   <li>Resolve the profile: the group's default, or - only where the profile trusts caller hints - the profile a
 *       validated {@code X-Task-Type} selects. A hint can never pick a profile that does not accept hints.</li>
 *   <li>Qualified now = the profile's qualified models whose evidence has not expired and whose registry row still
 *       has the digest the evidence was bound to. An expired policy, or an organization outside the profile's
 *       scope, qualifies nothing.</li>
 *   <li>Among the already-filtered candidates that are qualified now: the lowest declared blended price
 *       ({@code inputPer1k + outputPer1k}), ties by candidate order; an undeclared price ranks LAST, never as zero.
 *       With the profile's exploration share (at most 0.2, default 0), Thompson sampling over TRUSTED label counts
 *       chooses instead - still only among qualified models. A profile declaring {@code selection: bandit} hands
 *       the qualified candidates to the reward-learning bandit instead of ranking them by price.</li>
 *   <li>No qualified candidate survived the filters: the first model of the declared baseline chain that did.
 *       None did: refuse ({@code no_eligible_baseline}). Never the legacy random fallback.</li>
 * </ol>
 * Every decision carries a {@link QualityRouteConstraint}, which the router applies to affinity, family preference
 * and every fallback hop.
 *
 * <p>Price is the ranking key ONLY inside the qualified set; the qualification itself never sees price or speed.
 */
public class QualityGuardedStrategy implements ConstrainingStrategy {

    public static final String NAME = RoutingStrategies.QUALITY_GUARDED;
    private static final int NOMINAL_TOKENS = 1000;

    private final QualityPolicySnapshot snapshot;
    private final ModelRegistry registry;
    private final QualityLabelCounts counts;
    private final MeterRegistry meters;
    private final Supplier<Instant> clock;
    private final Supplier<RandomGenerator> rng;

    public QualityGuardedStrategy(QualityPolicySnapshot snapshot, ModelRegistry registry, QualityLabelCounts counts,
                                  MeterRegistry meters, Supplier<Instant> clock, Supplier<RandomGenerator> rng) {
        this.snapshot = snapshot;
        this.registry = registry;
        this.counts = counts == null ? QualityLabelCounts.NONE : counts;
        this.meters = meters;
        this.clock = clock;
        this.rng = rng;
    }

    /** Jev as a TASK SOURCE for profiles that declare {@code task_source: jev} (present only when Jev is enabled). */
    /** How a profile's served pipeline is computed; the configuration wires the cascade groups in. */
    private volatile dev.pointsman.gateway.quality.policy.QualityPipelines pipelines =
            dev.pointsman.gateway.quality.policy.QualityPipelines.none();

    public void setPipelines(dev.pointsman.gateway.quality.policy.QualityPipelines pipelines) {
        this.pipelines = pipelines;
    }

    private volatile dev.pointsman.gateway.routing.jev.JevProperties jevProps;
    private volatile dev.pointsman.gateway.routing.jev.JevClassifier jevClassifier;

    public void setJev(dev.pointsman.gateway.routing.jev.JevProperties props,
                       dev.pointsman.gateway.routing.jev.JevClassifier classifier) {
        this.jevProps = props;
        this.jevClassifier = classifier;
    }

    /**
     * The reward-learning sampler for profiles that declare {@code selection: bandit}; absent (routing has no
     * bandit), those profiles rank by price, counted as {@code bandit_unavailable}.
     */
    private volatile dev.pointsman.gateway.routing.bandit.BanditStrategy bandit;

    public void setBandit(dev.pointsman.gateway.routing.bandit.BanditStrategy bandit) {
        this.bandit = bandit;
    }

    /** The cost sampler for profiles that declare {@code selection: cost}; absent, they rank by price. */
    private volatile QualityCostSelector costSelector;

    public void setCostSelector(QualityCostSelector costSelector) {
        this.costSelector = costSelector;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public QualityRouteConstraint constraintFor(RoutingContext context, List<RouteCandidate> candidates) {
        String decisionId = UUID.randomUUID().toString();
        String group = context.groupName();
        UUID org = parseOrg(context.tenantId());
        var loaded = snapshot.current().orElse(null);
        if (loaded == null) {
            return refused(decisionId, group, null, "policy_absent", org);
        }
        List<QualityPolicySnapshot.RuntimeProfile> profiles = loaded.byGroup().get(group);
        if (profiles == null || profiles.isEmpty()) {
            return refused(decisionId, group, loaded.version(), "no_profile", org);
        }
        Resolved resolved = resolveProfile(profiles, context);
        QualityPolicySnapshot.RuntimeProfile profile = resolved.profile();
        if (profile == null) {
            return refused(decisionId, group, loaded.version(), "no_profile", org);
        }
        Instant now = clock.get();
        // The pipeline the request ACTUALLY went through: how its profile was chosen is part of what evidence about
        // it means (a profile reached by a Jev label is a different pipeline from the same profile by default).
        String pipeline = EvidenceKeys.sha256("pipeline/v1", group, profile.taskSource(),
                String.valueOf(profile.classifier()), resolved.reason(), "cache=bypass", "fallback=constrained-ladder");
        Set<String> qualified = new HashSet<>();
        Map<String, String> versions = new HashMap<>();
        String baselineReason;
        if (loaded.expired(now)) {
            baselineReason = "policy_expired";
        } else if (!profile.appliesTo(org)) {
            baselineReason = "profile_out_of_scope";
        } else if (profile.qualified().isEmpty()) {
            baselineReason = "none_qualified";
        } else {
            // Campaign 73 (Review 72 F2): judged on the snapshot the request was ADMITTED under - the one every attempt
            // is bound to - not on a later live read; an attempt whose live row has since changed is refused at
            // serialization, so a qualification can never be claimed for a configuration that was not judged.
            RegistrySnapshot reg = registryOf(context);
            int stale = 0;
            for (QualityPolicySnapshot.QualifiedModel q : profile.qualified().values()) {
                // Not counted here: the router calls this once more before select(), and select() counts the
                // outcome exactly once (baseline_evidence_stale when every qualified entry went stale).
                RegistrySnapshot.ModelEntry entry = reg.entry(q.model());
                // The pipeline is re-checked per request too: a cascade switched on, off or to another verifier for this
                // group after promotion is a different pipeline from the one the evidence was gathered through. A
                // pre-repair entry (no bound pipeline) never serves as qualified.
                if (entry == null || !q.evidenceExpiresAt().isAfter(now)
                        || !q.registryDigest().equals(RegistryDigests.of(entry))
                        || q.pipelineDigest() == null || !q.pipelineDigest().equals(pipelines.of(profile))
                        // C1: the relative evidence is about the EVALUATED baseline; a repointed baseline row is a
                        // baseline that was never compared, so the entry is stale (in memory: no database read)
                        || q.baselineDigest() == null
                        || !q.baselineDigest().equals(RegistryDigests.of(reg.entry(profile.baselineChain().get(0))))) {
                    stale++;
                } else {
                    qualified.add(q.model());
                    versions.put(q.model(), q.modelVersion());
                }
            }
            baselineReason = qualified.isEmpty() ? (stale > 0 ? "evidence_stale" : "none_qualified")
                    : "no_qualified_eligible";
        }
        // F1 (review 17 Oct 2026): a qualified model this organisation's quality labels put below the profile's
        // feedback floor is OUTSIDE this request's boundary, so no path can serve it - not the cost choice, not
        // exploration, not affinity or family preference, not a ladder hop. The floor comes from the SAME loaded
        // profile as the rest of the boundary. The declared baseline chain is never excluded. In memory only.
        Double floor = profile.feedbackFloor();
        Set<String> excluded = new HashSet<>();
        var cs = costSelector;
        if (floor != null && cs != null && !qualified.isEmpty()) {
            for (String model : qualified) {
                if (!profile.baselineChain().contains(model) && cs.belowFloor(org, profile.id(), model, floor)) {
                    excluded.add(model);
                }
            }
            qualified.removeAll(excluded);
            versions.keySet().removeAll(excluded);
            if (qualified.isEmpty()) {
                baselineReason = "feedback_floor";
            }
        }
        return new QualityRouteConstraint(decisionId, group, profile.id(), profile.profileDigest(), pipeline,
                loaded.version(), Set.copyOf(qualified), Map.copyOf(versions), profile.baselineChain(),
                baselineReason, null, profile.epsilon(), org, profile.rubricId(), profile.rubricVersion(),
                resolved.reason(), profile.selection(), floor, excluded);
    }

    @Override
    public RoutingDecision select(RoutingContext context, List<RouteCandidate> candidates) {
        return selectWithin(context, candidates, constraintFor(context, candidates));
    }

    /**
     * Chooses inside {@code constraint}, the boundary the router fixed for this request (F1): the same policy version,
     * qualified set and feedback exclusions its shortcuts and ladder use. A constraint of another kind (never passed by
     * the router) is replaced by this strategy's own.
     */
    @Override
    public RoutingDecision selectWithin(RoutingContext context, List<RouteCandidate> candidates,
                                        dev.pointsman.gateway.routing.strategy.RouteConstraint constraint) {
        QualityRouteConstraint c = constraint instanceof QualityRouteConstraint q ? q : constraintFor(context, candidates);
        if (!c.feedbackExcluded().isEmpty()) {
            count("feedback_excluded");
        }
        if (c.refusal() != null) {
            count("refused_" + c.refusal());
            throw new QualityPolicyUnavailableException(c.group(), c.refusal());
        }
        List<RouteCandidate> eligible = candidates.stream().filter(x -> c.qualified().contains(x.model())).toList();
        if (!eligible.isEmpty()) {
            if (c.epsilon() > 0 && rng.get().nextDouble() < c.epsilon()) {
                RouteCandidate explored = explore(c, eligible, registryOf(context));
                if (explored != null) {
                    count("explore");
                    return decision(explored, c, "quality:explore");
                }
            }
            if (c.costSelection()) {
                var cs = costSelector;
                if (cs != null) {
                    int tokens = dev.pointsman.gateway.routing.bandit.TaskTypeClassifier.estimateTokens(context.messages());
                    // The declared baseline is acceptable quality by definition, so the cost sampler may choose it too:
                    // a qualified model that costs MORE than the baseline is never forced (follow-up study, 16 Oct:
                    // classify had only Kimi qualified, at 11.9x Haiku's cost per request).
                    List<RouteCandidate> options = new ArrayList<>(eligible);
                    baselineCandidate(candidates, c).filter(b -> !options.contains(b)).ifPresent(options::add);
                    // the feedback floor is already applied: label-excluded models are not in c.qualified (F1)
                    RouteCandidate chosen = cs.choose(c.orgId(), c.profileId(), options, registryOf(context), tokens);
                    count("cost");
                    return new RoutingDecision(chosen, c.decisionId(), NAME, null, "quality:cost",
                            dev.pointsman.gateway.routing.strategy.DecisionContext.of(context.taskType(), tokens), c);
                }
                count("cost_unavailable");
            }
            if (c.banditSelection()) {
                RoutingDecision learned = learned(context, eligible, c);
                if (learned != null) {
                    count("bandit");
                    return learned;
                }
            }
            count("qualified");
            return decision(cheapest(eligible, registryOf(context)), c, "quality:qualified");
        }
        for (String model : c.baselineChain()) {
            for (RouteCandidate x : candidates) {
                if (model.equals(x.model())) {
                    count("baseline_" + c.baselineReason());
                    return decision(x, c, "quality:baseline:" + c.baselineReason());
                }
            }
        }
        count("refused_no_eligible_baseline");
        throw new QualityPolicyUnavailableException(c.group(), "no_eligible_baseline");
    }

    /**
     * {@code selection: bandit}: the sampler sees ONLY the qualified, already-filtered candidates, so it can prefer
     * among them but never widen them; the decision carries both the quality boundary (every fallback hop stays
     * inside it) and the sampling key and decision id the reward is attributed by. Null = rank by price instead:
     * no bandit wired, or the bandit's own unexpected-error fallback answered (that pick was not learned, and a
     * weighted-random draw is not the declared ranking).
     */
    private RoutingDecision learned(RoutingContext context, List<RouteCandidate> eligible, QualityRouteConstraint c) {
        var b = bandit;
        if (b == null) {
            count("bandit_unavailable");
            return null;
        }
        RoutingDecision d = b.select(context, eligible);
        if (d == null || d.samplingKey() == null || !dev.pointsman.gateway.routing.bandit.BanditStrategy.NAME.equals(d.strategy())
                || d.candidate() == null || !c.qualified().contains(d.candidate().model())) {
            count("bandit_unavailable");
            return null;
        }
        return new RoutingDecision(d.candidate(), d.decisionId(), NAME, d.samplingKey(),
                "quality:bandit:" + d.provenance(), d.context(), c);
    }

    /** The first model of the declared baseline chain that survived the filters, if any. */
    private static Optional<RouteCandidate> baselineCandidate(List<RouteCandidate> candidates, QualityRouteConstraint c) {
        for (String model : c.baselineChain()) {
            for (RouteCandidate x : candidates) {
                if (model.equals(x.model())) {
                    return Optional.of(x);
                }
            }
        }
        return Optional.empty();
    }

    private static RoutingDecision decision(RouteCandidate chosen, QualityRouteConstraint c, String provenance) {
        return new RoutingDecision(chosen, c.decisionId(), NAME, null, provenance, null, c);
    }

    /** The cost-first pick among already-qualified candidates (no exploration), for decision-only observation. */
    public RouteCandidate cheapestOf(List<RouteCandidate> eligible) {
        return cheapest(eligible, registry.snapshot());
    }

    /** The snapshot a decision judges: the request's pinned one, or the live registry outside the request path. */
    private RegistrySnapshot registryOf(RoutingContext context) {
        return context != null && context.pinnedRegistry() != null ? context.pinnedRegistry() : registry.snapshot();
    }

    RouteCandidate cheapest(List<RouteCandidate> eligible) {
        return cheapest(eligible, registry.snapshot());
    }

    /** Lowest declared blended price; undeclared ranks last; ties keep candidate order. */
    RouteCandidate cheapest(List<RouteCandidate> eligible, RegistrySnapshot reg) {
        List<RouteCandidate> ordered = new ArrayList<>(eligible);
        Map<RouteCandidate, Integer> position = new HashMap<>();
        for (int i = 0; i < eligible.size(); i++) {
            position.putIfAbsent(eligible.get(i), i);
        }
        ordered.sort(Comparator.<RouteCandidate, BigDecimal>comparing(x -> price(reg, x),
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(position::get)
                .thenComparing(RouteCandidate::id));
        return ordered.get(0);
    }

    private static BigDecimal price(RegistrySnapshot reg, RouteCandidate x) {
        RegistrySnapshot.ModelEntry e = reg.entry(x.model());
        if (e == null || e.inputPer1k() == null || e.outputPer1k() == null) {
            return null;
        }
        return reg.cost(x.model(), NOMINAL_TOKENS, NOMINAL_TOKENS);
    }

    /** Thompson over TRUSTED counts, one Beta(1+s, 1+f) draw per qualified candidate; null if any count is unknown. */
    private RouteCandidate explore(QualityRouteConstraint c, List<RouteCandidate> eligible, RegistrySnapshot reg) {
        RandomGenerator r = rng.get();
        RouteCandidate best = null;
        double bestDraw = -1;
        if (c.policyVersion() == null) {
            count("explore_unavailable");
            return null;
        }
        for (RouteCandidate x : eligible) {
            // A7: the counts of THIS serving context - the key a label for serving x now would be recorded under (the
            // same derivation as QualityServeDisclosure), so an old qualification's labels never steer exploration
            String servingKey = dev.pointsman.gateway.quality.EvidenceKeys.servingKey(c.orgId(), c.profileId(),
                    c.profileDigest(), x.model(), c.versionOf(x.model()),
                    dev.pointsman.gateway.quality.policy.RegistryDigests.of(reg == null ? null : reg.entry(x.model())),
                    c.pipelineDigest());
            var k = counts.trusted(new QualityLabelCounts.Context(c.policyVersion(), c.orgId(), c.profileId(),
                    x.model(), servingKey));
            if (k.isEmpty()) {
                count("explore_unavailable");
                return null;
            }
            double draw = beta(r, 1.0 + k.get().successes(), 1.0 + k.get().failures());
            if (draw > bestDraw) {
                bestDraw = draw;
                best = x;
            }
        }
        return best;
    }

    /** Beta(a, b) as X/(X+Y) with X~Gamma(a), Y~Gamma(b) (Marsaglia-Tsang, a, b >= 1 here). */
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

    private record Resolved(QualityPolicySnapshot.RuntimeProfile profile, String reason) {
    }

    /**
     * Profile selection, most specific first: a validated caller hint (only into a profile that trusts caller hints),
     * then - for groups with {@code task_source: jev} profiles - the Jev label (only into a Jev profile bound to the
     * classifier version now deployed), then the group default. Every route out of the first two is a closed reason;
     * nothing here can choose a profile a caller or a classifier was not permitted to choose, and the qualified set is
     * still the CHOSEN profile's own - a confident misclassification lands in a profile, never outside eligibility.
     */
    private Resolved resolveProfile(List<QualityPolicySnapshot.RuntimeProfile> profiles, RoutingContext ctx) {
        String hint = ctx.taskType();
        if (hint != null) {
            for (QualityPolicySnapshot.RuntimeProfile p : profiles) {
                if (p.hintsTrusted() && p.hintTaskTypes().contains(hint)) {
                    return new Resolved(p, "hint");
                }
            }
        }
        String reason = "default";
        if (profiles.stream().anyMatch(p -> "jev".equals(p.taskSource()))) {
            Resolved viaJev = jevProfile(profiles, ctx).orElse(new Resolved(null, "jev_no_profile"));
            if (viaJev.profile() != null) {
                return viaJev;
            }
            reason = viaJev.reason();
        }
        for (QualityPolicySnapshot.RuntimeProfile p : profiles) {
            if (p.defaultForGroup()) {
                return new Resolved(p, reason);
            }
        }
        return new Resolved(null, reason);
    }

    /** The Jev route, memoised per request (one classifier call however often this is asked). Empty profile = the
     *  default applies, with the reason. */
    private Optional<Resolved> jevProfile(List<QualityPolicySnapshot.RuntimeProfile> profiles, RoutingContext ctx) {
        var props = jevProps;
        var classifier = jevClassifier;
        if (props == null || classifier == null || !props.enabled()) {
            return Optional.of(new Resolved(null, "jev_unavailable"));
        }
        if (!props.allowedTenants().contains(ctx.tenantId())) {
            return Optional.of(new Resolved(null, "jev_tenant_not_allowed"));
        }
        dev.pointsman.gateway.routing.jev.JevAssessment a = ctx.jevMemo() != null
                ? ctx.jevMemo().once(() -> classifier.classify(ctx.messages()))
                : classifier.classify(ctx.messages());
        if (a.task() == null) {
            return Optional.of(new Resolved(null, "jev_" + a.reason()));
        }
        boolean versionMismatch = false;
        for (QualityPolicySnapshot.RuntimeProfile p : profiles) {
            if ("jev".equals(p.taskSource()) && p.hintTaskTypes().contains(a.task())) {
                if (props.model().equals(p.classifier())) {
                    return Optional.of(new Resolved(p, "jev:" + a.task()));
                }
                versionMismatch = true;
            }
        }
        return Optional.of(new Resolved(null, versionMismatch ? "classifier_version_mismatch" : "jev_no_profile"));
    }

    private QualityRouteConstraint refused(String decisionId, String group, Long version, String reason, UUID org) {
        return new QualityRouteConstraint(decisionId, group, null, null, null, version, Set.of(), Map.of(), List.of(),
                null, reason, 0.0, org, null, null, null);
    }

    private static UUID parseOrg(String tenant) {
        try {
            return tenant == null ? null : UUID.fromString(tenant);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private void count(String outcome) {
        if (meters != null) {
            meters.counter("pointsman.quality.decisions", "outcome", outcome).increment();
        }
    }
}
