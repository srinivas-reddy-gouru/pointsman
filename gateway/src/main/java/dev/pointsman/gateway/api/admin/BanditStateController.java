package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.quality.routing.QualityCostSelector;
import dev.pointsman.gateway.routing.bandit.BanditParameters;
import dev.pointsman.gateway.routing.bandit.BanditParametersRegistry;
import dev.pointsman.gateway.routing.bandit.SamplingKey;
import dev.pointsman.gateway.routing.bandit.ThompsonSampling.Beta;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.tenancy.ControlPlaneAuthz;
import dev.pointsman.gateway.tenancy.GatewayUserPrincipal;
import dev.pointsman.gateway.tenancy.Role;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import org.springframework.data.domain.Sort;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * P6b — {@code GET /admin/bandit/state}: what the router believes RIGHT NOW, read straight off the
 * in-memory {@link BanditParametersRegistry}. No table, no capture, no migration — this is the
 * {@code AtomicReference} snapshot, so it is a picture of the present, never a history.
 *
 * <p><b>Not-yet-fetched is not empty belief (M-LEARNING-NOT-FETCHED).</b> {@code current()} is null
 * until the first successful poll of the policy service. That state serializes as
 * {@code fetched: false} with no workloads — explicitly distinct from "the registry is populated but
 * this org has no bandit workloads" (fetched: true, workloads empty) and from "every arm sits at a
 * flat β(1,1) prior" (real, fetched belief). The three are different truths and the UI says so.
 *
 * <p><b>Scoping (M-CROSS-ORG-ISOLATION).</b> The sampling key is
 * {@code tenantId + ":" + taskType} (BanditStrategy:116, LinTSStrategy:79) where {@code tenantId} is
 * the org UUID string for org-scoped traffic. So the tenant predicate is a PREFIX match on
 * {@code org + ":"} — the delimiter is part of the prefix, so org "a" can never match org "ab". An
 * ADMIN reads every workload (or narrows with {@code ?org=}); a TENANT_ADMIN/VIEWER is pinned to
 * their own org and a client-supplied {@code ?org=} is ignored. Which model the router favors for
 * which workload is a tenant's own information.
 *
 * <p><b>LinTS is disclosed, never drawn as Beta (Ruling H, Option 1).</b> Contextual workloads carry
 * a linear model per arm, not one Beta — they are COUNTED into the response (scoped identically) so
 * the view can say "N sampling keys route via LinTS, shown separately", rather than silently omitting
 * them and implying the Beta view is the whole picture.
 */
@RestController
@RequestMapping("/admin/bandit")
public class BanditStateController {

    /**
     * OPTIONAL by construction: {@link BanditParametersRegistry} is
     * {@code @ConditionalOnProperty("pointsman.bandit.enabled")}, so with bandit routing off the bean does
     * not exist. The endpoint stays reachable and reports {@code enabled: false} — a third honest
     * state ("the feature is switched off") that must not be confused with "on but never fetched".
     */
    private final ObjectProvider<BanditParametersRegistry> registryProvider;
    private final long pollIntervalMs;
    private final ControlPlaneAuthz authz;

    public BanditStateController(ObjectProvider<BanditParametersRegistry> registryProvider,
                                 @Value("${pointsman.bandit.params-poll-ms:10000}") long pollIntervalMs,
                                 ControlPlaneAuthz authz) {
        this.registryProvider = registryProvider;
        this.pollIntervalMs = pollIntervalMs;
        this.authz = authz;
    }

    @GetMapping("/state")
    public BeliefStateResponse state(@RequestParam(required = false) UUID org) {
        BanditParametersRegistry registry = registryProvider.getIfAvailable();
        if (registry == null) {
            // Bandit routing is switched off entirely — there is no learner, so there is no belief.
            return new BeliefStateResponse(false, false, null, null, null, pollIntervalMs, List.of(), 0);
        }

        BanditParameters params = registry.current();
        if (params == null) {
            // Enabled, but never fetched. No belief exists yet — not an empty one, not a prior one.
            return new BeliefStateResponse(true, false, null, null, null, pollIntervalMs, List.of(), 0);
        }

        UUID scope = resolveOrgScope(org);
        // CORE-4 closing: today this seam call is EVIDENCE, not the protection - the old
        // evaluation admits any authenticated control-plane role, and the thing actually
        // keeping tenants apart is the server-injected query scope (untouched; two mechanisms
        // beat one). It becomes protection at the flip: a null resolved scope targets the
        // ROOT with an ADMIN floor (the ruled degradation), refusing grantless principals.
        authz.requireAtLeast("bandit.state",
                scope == null ? TargetKind.ROOT : TargetKind.ORG, scope,
                scope == null ? dev.pointsman.gateway.core.grant.Role.ADMIN
                        : dev.pointsman.gateway.core.grant.Role.VIEWER,
                authz.oldAnyRoleRule(Role.ADMIN, Role.TENANT_ADMIN, Role.VIEWER));
        String prefix = scope == null ? null : scope + ":";   // delimiter included — "a:" cannot match "ab:"

        List<Workload> workloads = new ArrayList<>();
        params.keys().forEach((samplingKey, arms) -> {
            if (prefix != null && !samplingKey.startsWith(prefix)) {
                return;
            }
            workloads.add(toWorkload(samplingKey, arms, params));
        });
        workloads.sort(Comparator.comparing(Workload::samplingKey));

        long lintsCount = params.lintsKeys().keySet().stream()
                .filter(k -> prefix == null || k.startsWith(prefix))
                .count();

        long ageSeconds = Math.max(0, (System.currentTimeMillis() - params.fetchedAtMs()) / 1000);
        return new BeliefStateResponse(true, true, params.version(),
                Instant.ofEpochMilli(params.fetchedAtMs()), ageSeconds, pollIntervalMs,
                workloads, lintsCount);
    }

    /** Bounded gateway read of the already-held learner snapshot. Does not change polling or learning. */
    @GetMapping("/state/page")
    public PagedBelief statePage(@RequestParam(required = false) UUID org,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "25") int size,
            @RequestParam(defaultValue = "") String search) {
        AdminPaging.browse(page, size, search, Sort.unsorted());
        UUID scope = authorizedScope(org);
        var registry = registryProvider.getIfAvailable();
        var params = registry == null ? null : registry.current();
        if (params == null) return new PagedBelief(registry != null, false, null, null, null, pollIntervalMs,
                List.of(), 0, 0, page, size);
        String prefix = scope == null ? null : scope + ":";
        String needle = search.strip().toLowerCase(java.util.Locale.ROOT);
        var keys = params.keys().keySet().stream().filter(k -> prefix == null || k.startsWith(prefix))
                .filter(k -> k.toLowerCase(java.util.Locale.ROOT).contains(needle)).sorted().toList();
        var rows = keys.stream().skip((long) page * size).limit(size).map(k -> {
            var parsed = SamplingKey.parse(k);
            return new WorkloadSummary(k, parsed.tenant(), parsed.taskType(), parsed.compositionLabel(),
                    parsed.ts2() ? "ts2" : "ts1", List.of(), params.keys().get(k).size());
        }).toList();
        long lints = params.lintsKeys().keySet().stream().filter(k -> prefix == null || k.startsWith(prefix)).count();
        return new PagedBelief(true, true, params.version(), Instant.ofEpochMilli(params.fetchedAtMs()),
                Math.max(0, (System.currentTimeMillis() - params.fetchedAtMs()) / 1000), pollIntervalMs,
                rows, lints, keys.size(), page, size);
    }

    @GetMapping("/state/arms")
    public ArmPage arms(@RequestParam(name = "sampling_key") String key, @RequestParam(required = false) UUID org,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "25") int size,
            @RequestParam(defaultValue = "") String search) {
        AdminPaging.browse(page, size, search, Sort.unsorted());
        if (key.length() > 1000) throw dev.pointsman.gateway.tenancy.AdminException.badRequest("sampling_key is too long");
        UUID scope = authorizedScope(org);
        if (scope != null && !key.startsWith(scope + ":")) throw dev.pointsman.gateway.tenancy.AdminException.notFound("unknown workload");
        var registry = registryProvider.getIfAvailable();
        var params = registry == null ? null : registry.current();
        if (params == null || !params.keys().containsKey(key)) throw dev.pointsman.gateway.tenancy.AdminException.notFound("unknown workload");
        var arms = params.keys().get(key);
        String needle = search.strip().toLowerCase(java.util.Locale.ROOT);
        var ids = arms.keySet().stream().filter(id -> id.toLowerCase(java.util.Locale.ROOT).contains(needle))
                .sorted(Comparator.<String>comparingDouble(id -> mean(arms.get(id))).reversed().thenComparing(id -> id)).toList();
        var rows = ids.stream().skip((long) page * size).limit(size)
                .map(id -> armBelief(key, id, arms.get(id), params)).toList();
        return new ArmPage(rows, ids.size(), arms.size(), params.version(), page, size);
    }

    private UUID authorizedScope(UUID org) {
        UUID scope = resolveOrgScope(org);
        if (scope == null && principal().getRole() != Role.ADMIN) throw new AccessDeniedException("no tenant scope");
        authz.requireAtLeast("bandit.state", scope == null ? TargetKind.ROOT : TargetKind.ORG, scope,
                scope == null ? dev.pointsman.gateway.core.grant.Role.ADMIN : dev.pointsman.gateway.core.grant.Role.VIEWER,
                authz.oldAnyRoleRule(Role.ADMIN, Role.TENANT_ADMIN, Role.VIEWER));
        return scope;
    }

    public record ArmPage(List<ArmBelief> items, long total, @JsonProperty("arm_total") long armTotal,
                          long version, int page, int size) { }
    public record WorkloadSummary(@JsonProperty("sampling_key") String samplingKey, String tenant,
            @JsonProperty("task_type") String taskType, @JsonProperty("reward_composition") String rewardComposition,
            @JsonProperty("learning_semantics") String learningSemantics,
            List<ArmBelief> arms, @JsonProperty("arm_total") int armTotal) { }
    public record PagedBelief(boolean enabled, boolean fetched, Long version,
            @JsonProperty("fetched_at") Instant fetchedAt, @JsonProperty("age_seconds") Long ageSeconds,
            @JsonProperty("poll_interval_ms") long pollIntervalMs, List<WorkloadSummary> workloads,
            @JsonProperty("lints_key_count") long lintsCount, long total, int page, int size) { }

    /**
     * {@code GET /admin/bandit/cost-state} (16 Oct 2026): what the in-process cost sampler has learned - per state (a
     * {@code strategy: bandit, objective: cost} group per tenant, or a quality profile with {@code selection: cost}),
     * per member: observed cost against the declared price, the share of calls that completed, and how many
     * observations (decayed) that rests on. An ADMIN sees every tenant; anyone else sees their own org's states only
     * (server-injected, the same chokepoint as the belief read). A profile serving every organisation mixes tenants'
     * observations, so only an ADMIN sees it. The numbers are this instance's memory: a restart starts again from
     * declared prices, which the response says.
     */
    @GetMapping("/cost-state")
    public CostStateResponse costState(@RequestParam(required = false) UUID org,
                                       @RequestParam(defaultValue = "0") int page,
                                       @RequestParam(defaultValue = "" + AdminPaging.DEFAULT_PAGE_SIZE) int size) {
        UUID scope = resolveOrgScope(org);
        authz.requireAtLeast("bandit.state",
                scope == null ? TargetKind.ROOT : TargetKind.ORG, scope,
                scope == null ? dev.pointsman.gateway.core.grant.Role.ADMIN
                        : dev.pointsman.gateway.core.grant.Role.VIEWER,
                authz.oldAnyRoleRule(Role.ADMIN, Role.TENANT_ADMIN, Role.VIEWER));
        var direct = directLearning == null ? null : directLearning.getIfAvailable();
        String learnFromDirect = direct == null ? null : direct.mode();
        var sampler = costSampler == null ? null : costSampler.getIfAvailable();
        int boundedPage = Math.max(0, page);
        int boundedSize = Math.min(Math.max(1, size), AdminPaging.MAX_PAGE_SIZE);
        if (sampler == null) {
            return new CostStateResponse(learnFromDirect, boundedPage, boundedSize, 0, List.of(), null);
        }
        String tenant = scope == null ? null : scope.toString();
        List<String> keys = sampler.scopes().stream()
                .filter(k -> tenant == null || tenant.equals(QualityCostSelector.describe(k).tenant()))
                .toList();
        List<CostScope> rows = keys.stream().skip((long) boundedPage * boundedSize).limit(boundedSize)
                .map(k -> {
                    QualityCostSelector.ScopeName n = QualityCostSelector.describe(k);
                    List<CostMember> members = sampler.arms(k).stream()
                            .map(a -> new CostMember(a.provider(), a.model(), a.observations(), a.costVsDeclared(),
                                    a.completed(), a.price(), a.pricedUpdates(), a.reliabilityUpdates(),
                                    a.failureUpdates()))
                            .toList();
                    return new CostScope(n.kind(), n.tenant(), n.name(), sampler.priorCostVsDeclared(k), members);
                })
                .toList();
        return new CostStateResponse(learnFromDirect, boundedPage, boundedSize, keys.size(), rows, sampler.instance());
    }

    private ObjectProvider<QualityCostSelector> costSampler;
    private ObjectProvider<dev.pointsman.gateway.routing.bandit.DirectRequestLearning> directLearning;

    @org.springframework.beans.factory.annotation.Autowired
    void setCostSources(ObjectProvider<QualityCostSelector> costSampler,
                        ObjectProvider<dev.pointsman.gateway.routing.bandit.DirectRequestLearning> directLearning) {
        this.costSampler = costSampler;
        this.directLearning = directLearning;
    }

    /** The isolation chokepoint — P6a's shape, adapted to the in-memory prefix predicate. */
    private UUID resolveOrgScope(UUID clientOrg) {
        GatewayUserPrincipal actor = principal();
        if (actor == null) {
            throw new AccessDeniedException("unauthenticated");
        }
        if (actor.getRole() == Role.ADMIN) {
            return clientOrg;                 // null = every tenant's workloads
        }
        return actor.getOrgId();              // server-injected; a client-supplied org is ignored
    }

    /** Split the sampling key back into its parts through the construction's own seam. */
    private static Workload toWorkload(String samplingKey, Map<String, Beta> arms,
                                       BanditParameters params) {
        SamplingKey parsed = SamplingKey.parse(samplingKey);
        String tenant = parsed.tenant();
        String taskType = parsed.taskType() == null ? samplingKey : parsed.taskType();

        List<ArmBelief> beliefs = arms.entrySet().stream()
                .map(e -> armBelief(samplingKey, e.getKey(), e.getValue(), params))
                .sorted(Comparator.comparingDouble(ArmBelief::mean).reversed().thenComparing(ArmBelief::arm))
                .toList();
        return new Workload(samplingKey, tenant, taskType, parsed.compositionLabel(),
                parsed.ts2() ? "ts2" : "ts1", beliefs);
    }

    /** One arm as both the full and the paged belief reads publish it: the posterior, the seeded and live shares, and
     *  for a ts2 workload the three separate quantities (effective mass, observed and rated decisions). */
    private static ArmBelief armBelief(String samplingKey, String arm, Beta beta, BanditParameters params) {
        double originalSeed = params.originalSeedStrengthFor(samplingKey, arm);
        double evidence = beta.alpha() + beta.beta() - 2.0;
        BanditParameters.Coverage coverage = params.coverageFor(samplingKey, arm);
        return new ArmBelief(arm, beta.alpha(), beta.beta(), mean(beta), originalSeed,
                Math.max(0.0, evidence - originalSeed), Math.max(0.0, evidence),
                coverage == null ? null : coverage.observed(), coverage == null ? null : coverage.rated());
    }

    private static double mean(Beta b) {
        double n = b.alpha() + b.beta();
        return n > 0 ? b.alpha() / n : 0.5;
    }

    private static GatewayUserPrincipal principal() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof GatewayUserPrincipal p ? p : null;
    }

    // ── wire shapes (snake_case) ─────────────────────────────────────────────────────

    /**
     * One arm's current Beta belief. The posterior mean travels with it so the UI ranks identically.
     *
     * <p><b>ts2 workloads (accountable-learning contract, 17 Oct 2026) do not have the problem the next paragraph
     * describes.</b> Under ts2 every terminal observation is ONE unit and a rating revises its decision's unit instead
     * of adding pseudo-observations, so a rating workload does not gain confidence faster per request.
     * {@code effective_mass} is the discounted evidence alpha+beta-2 the sampler draws from; {@code observed_decisions}
     * and {@code rated_decisions} count applied observations and the rated ones among them. The paragraph below holds
     * for ts1 workloads (frozen legacy keys, {@code learning_semantics: "ts1"}), where both counts are null.
     *
     * <p><b>ts1: alpha+beta is an OBSERVATION COUNT, and not every observation cost one request.</b> A
     * late signal (an explicit rating) is delivered as {@code weights.explicit} observations so its
     * configured weight survives arriving after the composition it belonged to. That inflates
     * CONFIDENCE as well as influence: a workload that rates every answer accumulates evidence
     * several times faster per request than one that rates none, so any σ-based convergence
     * predicate computed from these numbers — including the one this surface's own consumers use —
     * reads "converged" sooner for rating workloads. The ranking is unaffected; the tightness is
     * not. Documented at {@code ThompsonSampler.update}, where the trade was taken.
     *
     * <p><b>And since R7 some of it may not be traffic at all.</b> A warm-started arm carries an
     * OFFLINE PRIOR - a bake-off measurement worth N pseudo-observations - inside the same
     * alpha+beta. {@code seeded_observations} is the strength the operator seeded the arm with
     * ORIGINALLY (the learner publishes it as {@code original_seed_strength} since R8, the
     * September 2026 review): it is provenance, not a share of the current belief, because the
     * learner's discount and cap shrink alpha+beta while this number stays what it was on the
     * day of the seed. It is here so an operator can tell "this arm is favoured because we
     * watched it work" from "this arm is favoured because someone seeded it", which are
     * different facts that warrant different actions. {@code live_observations} is
     * alpha+beta-2 minus that original strength, floored at zero: a FLOOR on the live share, for
     * two reasons - a weighted late signal counts as several observations, and whatever remains
     * of the original prior after decay can only be smaller than the original - so read it as
     * "at least this much of this belief is your traffic".
     *
     * <p>The wire name {@code seeded_observations} is kept: the dashboard reads it, and the
     * dashboard is owned elsewhere. What the number MEANS is stated above and in the learner.
     */
    public record ArmBelief(String arm, double alpha, double beta, double mean,
                           @JsonProperty("seeded_observations") double originalSeedStrength,
                           @JsonProperty("live_observations") double liveObservations,
                           // ts2 (accountable-learning contract): three different quantities, never blended. The
                           // discounted mass the posterior holds now (alpha + beta - 2), the terminal observations
                           // applied, and how many of those carry a rating. The counts are null for a ts1 workload,
                           // whose alpha + beta counted weighted rating pseudo-observations and cannot be split.
                           @JsonProperty("effective_mass") double effectiveMass,
                           @JsonProperty("observed_decisions") Long observedDecisions,
                           @JsonProperty("rated_decisions") Long ratedDecisions) { }

    /**
     * One sampling key = one workload (tenant x task type x reward composition), arms ranked by
     * posterior mean.
     *
     * <p><b>{@code reward_composition} is not decoration.</b> A Beta posterior is a belief about
     * ONE reward definition, so two workloads that differ only in this field are two different
     * beliefs about the same tenant and task and must never be read as one - which is exactly why
     * the composition rides the key rather than sitting in a config file the surface would have to
     * be trusted to have read. {@code "additive"} is the default shape; a workload trained under
     * another names it.
     */
    public record Workload(
            @JsonProperty("sampling_key") String samplingKey,
            String tenant,
            @JsonProperty("task_type") String taskType,
            @JsonProperty("reward_composition") String rewardComposition,
            // ts2 or ts1: the rule this workload's evidence was learned under (ts1 workloads are frozen legacy keys)
            @JsonProperty("learning_semantics") String learningSemantics,
            List<ArmBelief> arms) { }

    /**
     * THREE distinct truths, never collapsed into one "empty":
     * <ol>
     *   <li>{@code enabled == false} — bandit routing is switched off; there is no learner at all.</li>
     *   <li>{@code enabled && !fetched} — the learner is on but the registry has never been
     *       populated (policy service not yet reached).</li>
     *   <li>{@code fetched} with empty {@code workloads} — live belief exists, just none for this
     *       scope. (Distinct again from a workload whose arms all sit at a flat β(1,1) prior, which
     *       is real, fetched belief.)</li>
     * </ol>
     */
    /**
     * One cost-sampler member: {@code observations} is the decayed count its estimate rests on (0 = the declared price
     * alone); {@code cost_vs_declared} is the multiplier on the declared-price estimate that selection centres on,
     * shrunk toward the group's pooled multiplier ({@code prior_cost_vs_declared}) while its own observations are few
     * - 1.0 = as declared, which is day one; {@code completed} is the estimated share of calls that returned.
     */
    /**
     * One ARM of a cost-sampler state (review 17 Oct 2026, F2/F3): the same model behind two providers is two members.
     * {@code cost_vs_declared} is null for a {@code free} or {@code unknown} price, which has no multiplier; {@code price}
     * is null only before the arm was first priced.
     */
    /**
     * F3 (closure batch, 18 Oct 2026): {@code priced_updates}, {@code reliability_updates} and {@code failure_updates}
     * count the updates APPLIED to the member since the sampler started - cumulative and never discounted, unlike
     * {@code observations}, which ages and can hold steady under steady traffic. Bound them to the response's
     * {@code sampler_instance}: a different instance is a restart, counted from zero again.
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record CostMember(String provider, String model, double observations,
                             @JsonProperty("cost_vs_declared") Double costVsDeclared, double completed, String price,
                             @JsonProperty("priced_updates") long pricedUpdates,
                             @JsonProperty("reliability_updates") long reliabilityUpdates,
                             @JsonProperty("failure_updates") long failureUpdates) { }

    /**
     * One cost-sampler state: a bandit group of one tenant ({@code group}) or a quality profile ({@code profile}).
     * {@code prior_cost_vs_declared} is the group's pooled multiplier, what a member with no evidence of its own is judged
     * at (1.0 on day one); each member's {@code cost_vs_declared} is shrunk toward it (finding CS, 17 Oct 2026).
     */
    public record CostScope(String kind, String tenant, String name,
                            @JsonProperty("prior_cost_vs_declared") double priorCostVsDeclared,
                            List<CostMember> members) { }

    /** {@code learn_from_direct} is the operator's setting (off | observe), null when the bean is absent. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record CostStateResponse(
            @JsonProperty("learn_from_direct") String learnFromDirect,
            int page, int size,
            @JsonProperty("total_items") int totalItems,
            List<CostScope> scopes,
            // F3: the in-process sampler's identity (null when there is none); a new value is a restart
            @JsonProperty("sampler_instance") String samplerInstance) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record BeliefStateResponse(
            boolean enabled,
            boolean fetched,
            Long version,
            @JsonProperty("fetched_at") Instant fetchedAt,
            @JsonProperty("age_seconds") Long ageSeconds,
            @JsonProperty("poll_interval_ms") long pollIntervalMs,
            List<Workload> workloads,
            @JsonProperty("lints_key_count") long lintsKeyCount) { }
}
