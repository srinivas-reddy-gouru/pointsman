package dev.pointsman.gateway.routing;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import dev.pointsman.gateway.api.RouteDirectives;
import dev.pointsman.gateway.proxy.ProviderCallOutcome;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.CandidateResolver.ResolvedGroup;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;

/**
 * REQ-S9-02/03/04 — THE fallback ladder (availability mode, the default; D-S9-0 RULED). One
 * mechanism subsuming the four that existed before it (Phase-0 V-13): the per-candidate chain in
 * the router, the tier-escalation loop, the health/cooldown filtering, and — as rung 0 — the
 * existing Resilience4j same-deployment Retry (which stays where it is, inside
 * {@code resilientComplete}: {@code pointsman.fallback.same-retries} documents onto R4j
 * {@code max-attempts}; the ladder itself starts at rung 1, so the double-retry bug cannot
 * exist).
 *
 * <p>Rungs, in order, every rung ⊂ E(r) ∩ healthy, re-derived per hop ({@link #next} recomputes
 * against live breaker/cooldown state — a deployment cooled between hops is skipped):
 * <ol start="1">
 *   <li>other deployments of the SAME model;</li>
 *   <li value="15">the EXPLICIT {@code fallback_model} chain (label 15, the "1.5" mnemonic —
 *       label 6 is already emitted by the context-window override and renumbering an emitted
 *       telemetry value is a silent breaking change). The operator-declared chain rooted at the
 *       primary, followed transitively link-by-link with a cycle guard; operator intent beats
 *       the heuristics below, but trying the exact requested model everywhere comes first.
 *       Every link passes the SAME {@code eligible()} gate as every other rung — the pointer
 *       changes candidate ORDER, never ELIGIBILITY. A model with no {@code fallback_model}
 *       yields an EMPTY rung, skipped exactly like an unconfigured tier rung — the majority
 *       path is byte-identical to the pre-rung ladder.</li>
 *   <li value="2">same {@code family} (registry column);</li>
 *   <li>same tier (catalog {@code tier} attribute);</li>
 *   <li>one tier UP — quality-preserving ({@code pointsman.fallback.allow-tier-up});</li>
 *   <li>one tier DOWN — last resort ({@code pointsman.fallback.allow-tier-down}).</li>
 * </ol>
 * Tier up/down navigate the configured group chain ({@code escalationTarget}/{@code downgradeTo}
 * — the only tier ORDER source); rungs 4–5 are empty when no tier groups are configured.
 *
 * <p><b>Consistency mode</b> (REQ-S9-03): the ladder truncates after rung 1 — same model, any
 * route; never a different model. <b>Error-typed override</b> (REQ-S9-04):
 * {@code ContextLengthExceeded} abandons rung order for the window-ascending chain (next E(r)
 * member with a STRICTLY larger declared context window); a caller error never ladders at all
 * (checked by the caller via {@link ProviderCallOutcome#advancesLadder()}).
 *
 * <p><b>Preference ordering</b> (REQ-S9-09, soft): within a rung — {@code fastest} = known
 * rolling latency ascending, unmeasured LAST (fallback wants known-good first; the probe-first
 * bias belongs to the primary strategy, not the recovery path); {@code cheapest} = blended $/1k
 * ascending, unpriced last; {@code balanced} = stable derivation order.
 */
@Component
public class FallbackLadder {

    private static final Logger log = LoggerFactory.getLogger(FallbackLadder.class);

    /** The explicit {@code fallback_model} rung's path label — "1.5" as an int (0–6 taken). */
    static final int EXPLICIT = 15;

    /** The walk order: same-model, then the operator's explicit chain, then the heuristics. */
    private static final int[] WALK = {1, EXPLICIT, 2, 3, 4, 5};

    private final CandidateResolver candidateResolver;
    private final DeploymentRegistry deploymentRegistry;
    private final CircuitBreakerRegistry cbRegistry;
    private final CooldownCache cooldownCache;
    /** Arc G: the ladder's half of the two-sided reader change - see {@link #healthy}. REQUIRED
     *  for the same reason HealthFilter's is: a rung still asking "is this deployment cooled"
     *  after the write re-keyed would never exclude anything. */
    private final ProviderCredentialPool credentials;
    private final int maxAttempts;
    private final boolean allowTierUp;
    private final boolean allowTierDown;

    private final int cooldownSeconds;

    public FallbackLadder(CandidateResolver candidateResolver,
                          DeploymentRegistry deploymentRegistry,
                          CircuitBreakerRegistry cbRegistry,
                          CooldownCache cooldownCache,
                          ProviderCredentialPool credentials,
                          @Value("${pointsman.fallback.max-attempts:5}") int maxAttempts,
                          @Value("${pointsman.fallback.allow-tier-up:true}") boolean allowTierUp,
                          @Value("${pointsman.fallback.allow-tier-down:true}") boolean allowTierDown,
                          @Value("${pointsman.routing.cooldown-seconds:5}") int cooldownSeconds) {
        this.candidateResolver = candidateResolver;
        this.deploymentRegistry = deploymentRegistry;
        this.cbRegistry = cbRegistry;
        this.cooldownCache = cooldownCache;
        this.credentials = credentials;
        this.maxAttempts = maxAttempts;
        this.allowTierUp = allowTierUp;
        this.allowTierDown = allowTierDown;
        this.cooldownSeconds = cooldownSeconds;
    }

    /** {@code Retry-After} for the exhaustion 503: the soonest a cooled provider re-enters. */
    public int retryAfterSeconds() {
        return cooldownSeconds;
    }

    /** The ladder's per-request walk bound, for projections that must not restate the default. */
    public int maxAttempts() {
        return maxAttempts;
    }

    /** Whether the ladder may escalate to a pricier tier, for the same reason. */
    public boolean allowTierDown() { return allowTierDown; }

    public boolean allowTierUp() {
        return allowTierUp;
    }

    // ── state ──────────────────────────────────────────────────────────────────

    /** One request's ladder walk. Mutable, request-scoped, never shared. */
    public static final class LadderState {
        private final PipelineContext pipeline;
        private final ResolvedGroup group;
        private final RouteDirectives directives;
        private final RouteCandidate primary;
        private final Set<String> attemptedDeployments = new LinkedHashSet<>();
        private final Set<String> attemptedModels = new LinkedHashSet<>();
        private final List<Integer> rungPath = new ArrayList<>();
        private int rungIndex = 0;   // cursor into WALK: {1, EXPLICIT, 2, 3, 4, 5}
        private int attempts = 1;   // the primary counts (REQ-S9-02 budget semantics)
        private String lastErrorLabel = "";
        private boolean budgetEliminated = false;   // B-7: at least one candidate lost the budget reserve
        /** The decision's destination boundary (quality-guarded routing); null = unconstrained, the
         *  pre-existing ladder exactly. Checked in {@link FallbackLadder#pick} for EVERY rung. */
        private dev.pointsman.gateway.routing.strategy.RouteConstraint constraint;
        private int constraintRefusals = 0;

        private LadderState(RouteCandidate primary, ResolvedGroup group,
                            PipelineContext pipeline, RouteDirectives directives) {
            this.primary = primary;
            this.group = group;
            this.pipeline = pipeline;
            this.directives = directives;
            this.attemptedDeployments.add(primary.id());
            this.attemptedModels.add(primary.model());
        }

        public RouteCandidate primary() {
            return primary;
        }

        /** Ordered, for {@code X-Attempted-Models} (REQ-S10-01). */
        public List<String> attemptedModels() {
            return List.copyOf(attemptedModels);
        }

        public List<String> attemptedDeployments() {
            return List.copyOf(attemptedDeployments);
        }

        /**
         * RT-3 (REQ-S7-04): the deployment ids genuinely on the table when {@code servingArmId} was
         * selected — the group's candidates minus those already attempted-and-failed BEFORE it (the
         * serving arm and any not-yet-tried siblings remain). For a primary serve (nothing failed yet)
         * this is the full group set, so the reward baseline is unchanged there; a fallback serve is
         * re-based to what was actually available at its selection.
         */
        public List<String> servingRungCandidateIds(String servingArmId) {
            return group.candidates().stream()
                    .map(RouteCandidate::id)
                    .filter(id -> id.equals(servingArmId) || !attemptedDeployments.contains(id))
                    .toList();
        }

        public int attempts() {
            return attempts;
        }

        /** {@code "1>2>4"} — the closed-form rung path for {@code pointsman.fallback.path}. */
        public String rungPath() {
            StringBuilder sb = new StringBuilder();
            for (int r : rungPath) {
                if (sb.length() > 0) {
                    sb.append('>');
                }
                sb.append(r);
            }
            return sb.toString();
        }

        /** The rung the SERVING hop came from (0 = primary served). */
        public int lastRung() {
            return rungPath.isEmpty() ? 0 : rungPath.get(rungPath.size() - 1);
        }

        /** The outcome label of the failure that caused the most recent hop. */
        public String lastErrorLabel() {
            return lastErrorLabel;
        }

        public boolean laddered() {
            return !rungPath.isEmpty();
        }

        /** REQ-S4-07 (B-7): a candidate was eliminated for BUDGET (a lost reserve). Terminal exhaustion
         *  with this set is a 402 {@code budget_exhausted}, not a 503 {@code unavailable}. */
        public void markBudgetEliminated() {
            this.budgetEliminated = true;
        }

        public boolean budgetEliminated() {
            return budgetEliminated;
        }

        /** The boundary every hop is checked against, or null when the decision carried none. */
        public dev.pointsman.gateway.routing.strategy.RouteConstraint constraint() {
            return constraint;
        }

        /** How many otherwise-eligible hop candidates the constraint refused on this walk. */
        public int constraintRefusals() {
            return constraintRefusals;
        }

        /** The cheapest eligible price across attempted models — for the 402 body. Snapshot-priced;
         *  {@code null} if nothing was priced. */
        public String primaryModel() {
            return primary.model();
        }
    }

    public LadderState start(RouteCandidate primary, ResolvedGroup group,
                             PipelineContext pipeline, RouteDirectives directives) {
        return new LadderState(primary, group,
                pipeline, directives == null ? RouteDirectives.DEFAULTS : directives);
    }

    /** {@link #start} with the decision's destination boundary; a null constraint is the plain start. */
    public LadderState start(RouteCandidate primary, ResolvedGroup group, PipelineContext pipeline,
                             RouteDirectives directives,
                             dev.pointsman.gateway.routing.strategy.RouteConstraint constraint) {
        LadderState state = start(primary, group, pipeline, directives);
        state.constraint = constraint;
        return state;
    }

    // ── the walk ───────────────────────────────────────────────────────────────

    /**
     * The next hop after a failed attempt, or empty = exhausted (the caller raises the
     * structured 503). Re-derives the candidate universe against LIVE health state.
     */
    public Optional<RouteCandidate> next(LadderState state, ProviderCallOutcome outcome) {
        if (!outcome.advancesLadder()) {
            return Optional.empty();   // caller error: fail fast — no ladder (REQ-S9-04)
        }
        if (state.attempts >= maxAttempts) {
            log.info("[ladder] attempt budget exhausted ({} of {})", state.attempts, maxAttempts);
            return Optional.empty();
        }
        state.lastErrorLabel = outcome.label();

        // Error-typed override: context length hops to a STRICTLY larger window (REQ-S9-04).
        // Consistency mode cannot fix a context overflow with the same model — honest exhaustion.
        if (outcome instanceof ProviderCallOutcome.ContextLengthExceeded) {
            if (state.directives.consistency()) {
                return Optional.empty();
            }
            return pick(state, windowAscendingChain(state), 6);
        }

        while (state.rungIndex < WALK.length) {
            int rung = WALK[state.rungIndex];
            // REQ-S9-03: same model only, any route. EXPLICIT (15) > 1, so the operator's
            // fallback chain — a DIFFERENT model by definition — is suppressed here too.
            if (state.directives.consistency() && rung > 1) {
                return Optional.empty();
            }
            if (rung == 4 && !allowTierUp) {
                state.rungIndex++;
                continue;
            }
            if (rung == 5 && !allowTierDown) {
                state.rungIndex++;
                continue;
            }
            Optional<RouteCandidate> hop = pick(state, rungCandidates(state, rung), rung);
            if (hop.isPresent()) {
                return hop;
            }
            state.rungIndex++;
        }
        return Optional.empty();
    }

    private static boolean permitted(LadderState state, RouteCandidate candidate) {
        if (state.constraint == null || state.constraint.permits(candidate)) {
            return true;
        }
        state.constraintRefusals++;
        return false;
    }

    private Optional<RouteCandidate> pick(LadderState state, List<RouteCandidate> candidates, int rung) {
        // RULED exception to REQ-S9-09's within-rung preference ordering: the EXPLICIT rung is
        // an operator-DECLARED chain (A → B → C means try in THAT order). Preference is a
        // heuristic; the chain is intent — intent wins, so chain order stays authoritative.
        Comparator<RouteCandidate> order =
                rung == EXPLICIT ? (a, b) -> 0 : preferenceOrder(state);
        return candidates.stream()
                .filter(c -> !state.attemptedDeployments.contains(c.id()))
                // THE quality boundary for fallback (quality-guarded routing): every rung - same model,
                // explicit chain, family, tier, neighbouring groups, larger window - funnels through this
                // one method, so a hop outside the decision's constraint is impossible rather than merely
                // unlikely. Null constraint: the filter passes everything, as before.
                .filter(c -> permitted(state, c))
                .filter(this::healthy)
                .sorted(order)
                .findFirst()
                .map(c -> {
                    state.attemptedDeployments.add(c.id());
                    state.attemptedModels.add(c.model());
                    state.rungPath.add(rung);
                    state.attempts++;
                    log.info("[ladder] rung {} → {} (attempt {} of {}, after {})",
                            rung, c.id(), state.attempts, maxAttempts, state.lastErrorLabel);
                    return c;
                });
    }

    // ── explain (admin tooling — Phase 3 seam) ─────────────────────────────────

    /** One rung of an explain walk: the engine's own candidate pool for that rung, in the
     *  walk's own numbering ({@link #EXPLICIT} = the 1.5 chain). {@code allowed} is false for a
     *  tier rung the configuration forbids — listed and marked, never hidden. */
    public record ExplainRung(int rung, boolean allowed, List<RouteCandidate> candidates) { }

    /**
     * The ladder's rungs for {@code primary}, derived by the SAME private {@code rungCandidates}
     * the live walk uses — the whole point: an explain that shares the walk's derivation cannot
     * drift from it. Differences from a live walk, both deliberate:
     * <ul>
     *   <li><b>Nothing is attempted.</b> The live walk excludes already-tried deployments; an
     *       explain answers "who could serve", so the attempted sets are cleared and the primary
     *       itself is listed on rung 1.</li>
     *   <li><b>Nothing is picked and nothing is dispatched.</b> Health (breaker/cooldown) is NOT
     *       applied here — the caller reads it per entry via {@link #breakerState}/{@link #onCooldown}
     *       and composes its own standing verdict, so a hypothesis ("provider X is down") can
     *       overlay the live reads without touching anything real.</li>
     * </ul>
     * Each deployment appears at its FIRST rung only (the live walk's attempted-set gives the
     * same property); rung order is the walk's own.
     */
    public List<ExplainRung> explainRungs(RouteCandidate primary, ResolvedGroup group,
                                          PipelineContext pipeline) {
        LadderState state = new LadderState(primary, group, pipeline, RouteDirectives.DEFAULTS);
        state.attemptedDeployments.clear();
        state.attemptedModels.clear();
        List<ExplainRung> out = new ArrayList<>();
        Set<String> listed = new LinkedHashSet<>();
        for (int rung : WALK) {
            boolean allowed = !(rung == 4 && !allowTierUp) && !(rung == 5 && !allowTierDown);
            List<RouteCandidate> pool = new ArrayList<>();
            for (RouteCandidate c : rungCandidates(state, rung)) {
                if (listed.add(c.id())) {
                    pool.add(c);
                }
            }
            out.add(new ExplainRung(rung, allowed, List.copyOf(pool)));
        }
        return out;
    }

    /** The live breaker state for a provider — the same read {@link #healthy} makes. */
    public CircuitBreaker.State breakerState(String providerName) {
        // Through the one derivation, exactly as healthy() does. A raw by-name lookup CREATES the
        // breaker without the recording rule whenever it is the first to look, and a breaker
        // without that rule counts 429s as failures - which is how rate limits tripped providers
        // open. The explain view must not be able to manufacture one by being read first.
        return ProviderBreakers.forProvider(cbRegistry, providerName).getState();
    }

    /** The live cooldown state for a deployment — the same read {@link #healthy} makes. */
    public boolean onCooldown(String deploymentId) {
        return cooldownCache.isOnCooldown(deploymentId);
    }

    // ── rung derivation (every rung ⊂ E(r); health applied at pick time) ───────

    private List<RouteCandidate> rungCandidates(LadderState state, int rung) {
        RegistrySnapshot snapshot = snapshot(state);
        String primaryModel = state.primary.model();
        return switch (rung) {
            // 1 — other deployments of the SAME model: the stage-7 set's same-model members
            //     plus the snapshot's home deployment.
            case 1 -> {
                List<RouteCandidate> sameModel = new ArrayList<>();
                for (RouteCandidate c : state.group.candidates()) {
                    if (c.model().equals(primaryModel)) {
                        sameModel.add(c);
                    }
                }
                homeDeployment(snapshot, primaryModel).ifPresent(sameModel::add);
                yield sameModel;   // model unchanged ⇒ eligibility unchanged (primary ∈ E(r))
            }
            // 15 (EXPLICIT) — the operator-declared fallback_model chain (empty when unset:
            //     the majority path skips it exactly like an unconfigured tier rung).
            case EXPLICIT -> explicitFallbackChain(state, snapshot);
            // 2 — same family, per the registry's family column.
            case 2 -> {
                String family = familyOf(snapshot, primaryModel);
                yield family == null ? List.of()
                        : eligibleModels(state, snapshot,
                                id -> family.equals(familyOf(snapshot, id)) && !id.equals(primaryModel));
            }
            // 3 — same tier: the catalog tier attribute ∪ the stage-7 GROUP's own remaining
            //     candidates. The group IS the operator's equivalence set — for a RouteSet the
            //     delegated tier, for a Target the availability tail the pre-ladder chain used
            //     (estate parity: cross-provider fallback for concrete models keeps working).
            case 3 -> {
                List<RouteCandidate> sameTier = new ArrayList<>();
                String tier = tierOf(snapshot, primaryModel);
                if (tier != null) {
                    sameTier.addAll(eligibleModels(state, snapshot,
                            id -> tier.equals(tierOf(snapshot, id)) && !id.equals(primaryModel)));
                }
                for (RouteCandidate c : state.group.candidates()) {
                    if (!c.model().equals(primaryModel) && eligible(state, c.model())) {
                        sameTier.add(c);
                    }
                }
                yield sameTier;
            }
            // 4/5 — one tier up / down, navigating the configured group chain.
            case 4 -> tierNeighbor(state, snapshot, true);
            case 5 -> tierNeighbor(state, snapshot, false);
            default -> List.of();
        };
    }

    /**
     * The EXPLICIT rung's candidates: the {@code fallback_model} chain rooted at the primary,
     * followed transitively (A → B → B's fallback C …), in DECLARED order (never
     * preference-sorted — see {@link #pick}).
     *
     * <p>The {@code walked} set is the cycle guard AND the loop bound: a link already walked
     * (including the primary) terminates the derivation, so {@code A → B → A} cannot loop —
     * deliberately the ONLY termination condition besides an unset edge, so removing it is
     * loudly wrong rather than subtly lossy. Already-ATTEMPTED links are skipped as candidates
     * but still FOLLOWED (re-entry after B fails continues to C). Every link passes the same
     * {@code eligible()} gate as every other rung (A\* ∧ not-RETIRED ∧ requires(r)) — an
     * ineligible link is skipped as a candidate but its own fallback edge is still followed.
     * The pointer changes candidate ORDER, never ELIGIBILITY.
     */
    private List<RouteCandidate> explicitFallbackChain(LadderState state, RegistrySnapshot snapshot) {
        List<RouteCandidate> chain = new ArrayList<>();
        Set<String> walked = new LinkedHashSet<>();
        String current = state.primary.model();
        walked.add(current);
        while (true) {
            RegistrySnapshot.ModelEntry entry = snapshot.models().get(current);
            String next = entry == null ? null : entry.fallbackModel();
            if (next == null || !walked.add(next)) {
                break;   // unset edge ends the chain; a repeated link is a cycle — terminate
            }
            if (!state.attemptedModels.contains(next) && eligible(state, next)) {
                homeDeployment(snapshot, next).ifPresent(chain::add);
            }
            current = next;
        }
        return chain;
    }

    /** REQ-S9-04's context chain: E(r) members with a STRICTLY larger declared window, ascending. */
    private List<RouteCandidate> windowAscendingChain(LadderState state) {
        RegistrySnapshot snapshot = snapshot(state);
        Integer failedWindow = windowOf(snapshot, state.primary.model());
        int floor = failedWindow == null ? 0 : failedWindow;
        List<RouteCandidate> out = new ArrayList<>(eligibleModels(state, snapshot, id -> {
            Integer w = windowOf(snapshot, id);
            return w != null && w > floor;
        }));
        out.sort(Comparator.comparing(c -> {
            Integer w = windowOf(snapshot, c.model());
            return w == null ? Integer.MAX_VALUE : w;
        }));
        return out;
    }

    private List<RouteCandidate> tierNeighbor(LadderState state, RegistrySnapshot snapshot, boolean up) {
        String tier = tierOf(snapshot, state.primary.model());
        if (tier == null) {
            return List.of();
        }
        Optional<ResolvedGroup> neighbor = up
                ? candidateResolver.escalationTarget(tier)
                : candidateResolver.resolve(tier).map(ResolvedGroup::downgradeTo)
                        .filter(Objects::nonNull).flatMap(candidateResolver::resolve);
        return neighbor.map(g -> g.candidates().stream()
                        .filter(c -> eligible(state, c.model()))
                        .toList())
                .orElse(List.of());
    }

    /** Snapshot models matching {@code test}, ∈ E(r), as their home (provider, model) deployment. */
    private List<RouteCandidate> eligibleModels(LadderState state, RegistrySnapshot snapshot,
                                                java.util.function.Predicate<String> test) {
        List<RouteCandidate> out = new ArrayList<>();
        for (String id : snapshot.models().keySet()) {
            if (test.test(id) && eligible(state, id)) {
                homeDeployment(snapshot, id).ifPresent(out::add);
            }
        }
        return out;
    }

    private Optional<RouteCandidate> homeDeployment(RegistrySnapshot snapshot, String model) {
        RegistrySnapshot.ModelEntry entry = snapshot.models().get(model);
        return entry == null ? Optional.empty()
                : Optional.of(RouteCandidate.of(entry.provider(), model));
    }

    private boolean eligible(LadderState state, String model) {
        // No pipeline (legacy/unit callers) = no contract to enforce — mirrors CapabilityFilter.
        return state.pipeline == null || state.pipeline.eligible(model);
    }

    private RegistrySnapshot snapshot(LadderState state) {
        return state.pipeline == null
                ? new RegistrySnapshot(RegistrySnapshot.SEED_VERSION, java.util.Map.of(),
                        java.util.Map.of(), java.util.Map.of(), java.util.Map.of())
                : state.pipeline.snapshot();
    }

    /**
     * The ladder's own per-hop destination test, for a caller OUTSIDE the ladder that is about to dispatch (the
     * quality cascade's escalation, review 07 R1): Gate-2 against the request's pinned admission context (A*,
     * lifecycle, capability vector, context fit - {@link PipelineContext#violation}) and then live health (breaker and
     * credential availability). Null = dispatchable; otherwise why not, prefixed {@code unhealthy:} when only health
     * failed. A missing pipeline is a refusal here: an escalation has no "legacy caller" to excuse.
     */
    public String destinationViolation(PipelineContext pipeline, RouteCandidate candidate) {
        if (pipeline == null) {
            return "has no admission context to be checked against";
        }
        String v = pipeline.violation(candidate.model());
        if (v != null) {
            return v;
        }
        return healthy(candidate) ? null : "unhealthy: breaker open or no live outbound credential";
    }

    // ── health (strict per hop — the ladder IS the availability mechanism) ─────

    private boolean healthy(RouteCandidate candidate) {
        // Through the one derivation: a by-name lookup here CREATED the breaker without the
        // recording rule whenever the ladder looked before the router (ProviderBreakers).
        CircuitBreaker.State s = ProviderBreakers.forProvider(cbRegistry, candidate.providerName()).getState();
        if (s == CircuitBreaker.State.OPEN || s == CircuitBreaker.State.FORCED_OPEN) {
            return false;   // breaker stays per-PROVIDER (5xx)
        }
        // Arc G: the SECOND of the two readers, and it changes MEANING with the first. "Does this
        // deployment have any live outbound key", not "is this deployment cooled" - a rung whose
        // provider holds a fresh sibling key is still walkable.
        return credentials.available(candidate);
    }

    // ── preference (REQ-S9-09: an ordering, never an exclusion) ────────────────

    /** The same ordering, exposed for the PRIMARY selection (RouteSet candidates handed to the
     *  strategy are preference-ordered too — "model+deployment ordering for RouteSet"). */
    public Comparator<RouteCandidate> preferenceComparator(
            dev.pointsman.gateway.api.RouteDirectives.Preference preference, RegistrySnapshot snapshot) {
        return switch (preference) {
            case FASTEST -> Comparator.comparingDouble(c -> {
                OptionalDouble ms = deploymentRegistry.latencyMillis(c.id());
                return ms.isPresent() ? ms.getAsDouble() : Double.MAX_VALUE;
            });
            case CHEAPEST -> Comparator.comparing(c -> {
                BigDecimal price = blendedPrice(snapshot, c.model());
                return price == null ? new BigDecimal(Long.MAX_VALUE) : price;
            });
            case BALANCED -> (a, b) -> 0;
        };
    }

    private Comparator<RouteCandidate> preferenceOrder(LadderState state) {
        return switch (state.directives.preference()) {
            case FASTEST -> Comparator.comparingDouble(c -> {
                OptionalDouble ms = deploymentRegistry.latencyMillis(c.id());
                return ms.isPresent() ? ms.getAsDouble() : Double.MAX_VALUE;   // unmeasured last
            });
            case CHEAPEST -> Comparator.comparing(c -> {
                BigDecimal price = blendedPrice(snapshot(state), c.model());
                return price == null ? new BigDecimal(Long.MAX_VALUE) : price;   // unpriced last
            });
            case BALANCED -> (a, b) -> 0;   // stable: keeps derivation order
        };
    }

    // ── snapshot readers ───────────────────────────────────────────────────────

    private static String familyOf(RegistrySnapshot snapshot, String model) {
        RegistrySnapshot.ModelEntry e = snapshot.models().get(model);
        if (e == null) {
            return null;
        }
        if (e.family() != null) {
            return e.family();
        }
        Object fam = e.capabilities() == null ? null : e.capabilities().get("family");
        return fam == null ? null : String.valueOf(fam);
    }

    private static String tierOf(RegistrySnapshot snapshot, String model) {
        RegistrySnapshot.ModelEntry e = snapshot.models().get(model);
        Object tier = e == null || e.capabilities() == null ? null : e.capabilities().get("tier");
        return tier == null ? null : String.valueOf(tier).toLowerCase(Locale.ROOT);
    }

    private static Integer windowOf(RegistrySnapshot snapshot, String model) {
        RegistrySnapshot.ModelEntry e = snapshot.models().get(model);
        return e == null ? null : e.contextWindow();
    }

    private static BigDecimal blendedPrice(RegistrySnapshot snapshot, String model) {
        RegistrySnapshot.ModelEntry e = snapshot.models().get(model);
        if (e == null || e.inputPer1k() == null || e.outputPer1k() == null) {
            return null;
        }
        return e.inputPer1k().add(e.outputPer1k());
    }
}
