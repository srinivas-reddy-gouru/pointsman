package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.identity.EffectiveAllowSet;
import dev.pointsman.gateway.registry.Lifecycle;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.ResolutionOutcome.Disclosure;
import dev.pointsman.gateway.routing.ResolutionOutcome.Reason;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Gate 1 — name resolution over E(r) (S3). The resolution universe is
 * {@code E(r) = capabilityFilter(A*, requires(r))} (REQ-S3-02): every ladder step, tier/semantic
 * expansion, and blank-flow rung searches E(r) ONLY — there is no API here that can return a
 * model outside it (the {@link ResolutionOutcome.Denied} evidence field is the one deliberate
 * exception, REQ-S3-05). Disallowed models are not tested against and rejected; they are not in
 * the universe (the LiteLLM #8780/#26399/#21540 class, structurally impossible).
 *
 * <h2>The ladder (REQ-S3-03 — deterministic, first hit wins)</h2>
 * exact → alias (one hop) → retirement redirect via {@code successor_model} (one hop) →
 * normalized (case/trim/whitespace) → version-suffix prefix at a {@code -}/{@code .} boundary →
 * tier/semantic-group name → catalog check for DENIED → the UNRESOLVABLE flow. v1 is purely
 * deterministic — no fuzzy matching (D-S3-1, ruled): the prefix+alias+redirect ladder covers the
 * observed cases at a ~0 false-correction rate.
 *
 * <h2>Purity (REQ-S3-09)</h2>
 * The outcome is a pure function of (raw string, requires(r), A\*, snapshot, policy, config
 * groups): no clocks, no randomness, no I/O — RouteSet candidate ordering included (strategy
 * randomness lives in stage 7). The semantic rung delegates to the embedding matcher, which is
 * deterministic for a fixed model+config.
 */
@Component
public class ModelResolver {

    private static final Logger log = LoggerFactory.getLogger(ModelResolver.class);

    /** The raw resolution inputs a request contributes (spec: {@code resolve(RawModel, …)}). */
    public record RawModel(String requested, String keyDefault, ChatCompletionRequest body) { }

    private final RoutingProperties routing;
    private final CandidateResolver candidateResolver;
    private final SemanticGroupRouter semanticGroupRouter;   // null when no groups carry descriptions
    private final MeterRegistry meters;

    public ModelResolver(RoutingProperties routing,
                         CandidateResolver candidateResolver,
                         org.springframework.beans.factory.ObjectProvider<SemanticGroupRouter> semanticGroupRouter,
                         MeterRegistry meters) {
        this.routing = routing;
        this.candidateResolver = candidateResolver;
        this.semanticGroupRouter = semanticGroupRouter.getIfAvailable();
        this.meters = meters;
    }

    /** Stage 3. Precondition: A\* non-empty (stage 2 owns ∅). */
    public ResolutionOutcome resolve(RawModel raw, Requirements requirements,
                                     EffectiveAllowSet allowSet, RegistrySnapshot snapshot,
                                     ResolutionPolicy policy) {
        ResolutionOutcome outcome = resolveUnrecorded(raw, requirements, allowSet, snapshot, policy);
        record(outcome);
        return outcome;
    }

    /**
     * The same pure function WITHOUT counting the outcome on {@code pointsman_resolution_total}: exact-tokenizer
     * admission resolves while its count settles and records only the outcome it keeps ({@link #record}), so one
     * request is one resolution on the metric, as in estimate mode.
     */
    public ResolutionOutcome resolveUnrecorded(RawModel raw, Requirements requirements,
                                               EffectiveAllowSet allowSet, RegistrySnapshot snapshot,
                                               ResolutionPolicy policy) {
        // E(r): the capability-filtered A* — deterministically ordered (A* is TreeMap-backed).
        Set<String> eligible = new LinkedHashSet<>();
        for (String id : allowSet.modelIds()) {
            RegistrySnapshot.ModelEntry entry = snapshot.models().get(id);
            if (entry != null && entry.capabilityVector().satisfies(requirements)) {
                eligible.add(id);
            }
        }

        String requested = raw.requested() == null ? "" : raw.requested().strip();
        if (requested.isEmpty() && policy.omittedModel() == ResolutionPolicy.OmittedModel.REFUSE) {
            // fail fast (pointsman.resolution.omitted-model: refuse): no model, no guess
            return new ResolutionOutcome.UnservableStrict("", new Disclosure("", null, List.of()));
        }
        ResolutionOutcome outcome = requested.isEmpty()
                ? blankFlow(raw, requirements, eligible, allowSet, snapshot, policy, "", List.of())
                : ladder(requested, raw, requirements, eligible, allowSet, snapshot, policy);
        return outcome;
    }

    // ── the ladder ─────────────────────────────────────────────────────────────

    private ResolutionOutcome ladder(String requested, RawModel raw, Requirements requirements,
                                     Set<String> eligible, EffectiveAllowSet allowSet,
                                     RegistrySnapshot snapshot, ResolutionPolicy policy) {
        // REJECT mode: only exact ids are accepted; every other rung is off (REQ-S3-06).
        if (policy.unknownModel() == ResolutionPolicy.UnknownModel.REJECT) {
            if (eligible.contains(requested)) {
                return target(requested, Reason.EXACT, requested);
            }
            return deniedOrStrict(requested, requirements, eligible, allowSet, snapshot, policy);
        }

        // 1. exact
        if (eligible.contains(requested)) {
            return target(requested, Reason.EXACT, requested);
        }
        // 2. registry alias → concrete (one hop; aliases never chain — snapshot build enforces)
        String aliased = snapshot.aliases().get(requested);
        if (aliased != null && eligible.contains(aliased)) {
            return target(aliased, Reason.ALIAS, requested);
        }
        // 3. retirement redirect via successor_model (one hop)
        String redirected = successorOf(requested, snapshot);
        if (redirected != null && eligible.contains(redirected)) {
            return target(redirected, Reason.REDIRECT, requested);
        }
        // 4. normalized: case-fold, trim, collapse internal whitespace — over ids then aliases
        String normalized = normalize(requested);
        if (!normalized.equals(requested)) {
            for (String id : eligible) {
                if (normalize(id).equals(normalized)) {
                    return target(id, Reason.NORMALIZED, requested);
                }
            }
            String aliasNorm = null;
            for (var alias : snapshot.aliases().entrySet()) {
                if (normalize(alias.getKey()).equals(normalized) && eligible.contains(alias.getValue())) {
                    aliasNorm = alias.getValue();
                    break;
                }
            }
            if (aliasNorm != null) {
                return target(aliasNorm, Reason.NORMALIZED, requested);
            }
        }
        // A name that IS a catalog model is not a version suffix of another one. Without this, a key allowed only gpt-4o
        // that asked for the real gpt-4o-mini was served - and billed as - gpt-4o by the prefix rung below (v1
        // qualification gate 6, Q06.10: a key allowed only gpt-smoke asked for the registered gpt-smoke-b and got 200 from
        // gpt-smoke). It goes where a real catalog model outside E(r) belongs: DENIED, or NO_CAPABLE when it is allowed
        // but cannot serve the request. Aliases and retirement redirects resolved above, so none of them is lost here.
        if (snapshot.models().containsKey(requested)) {
            return deniedOrStrict(requested, requirements, eligible, allowSet, snapshot, policy);
        }
        // 5. version-suffix prefix: longest eligible id that prefixes the request at a -/. boundary
        String prefixHit = longestPrefixIn(requested, eligible);
        if (prefixHit != null) {
            return target(prefixHit, Reason.PREFIX, requested);
        }
        // 6. tier / semantic-group name → ROUTE_SET over E(r). An expansion emptied by E(r) falls
        //    through the ladder (the name resolves to nothing servable for THIS key+request; the
        //    fallback flow below may still serve — availability-preserving, disclosed as fallback).
        if (routing.groups().containsKey(requested)) {
            List<String> members = expandGroup(requested, eligible);
            if (!members.isEmpty()) {
                return new ResolutionOutcome.RouteSet(requested, members, Reason.TIER,
                        new Disclosure(requested, requested, List.of(Reason.TIER)));
            }
        }
        // 7. evident intent? (REQ-S3-05) — then the UNRESOLVABLE flow (REQ-S3-06)
        return deniedOrStrict(requested, requirements, eligible, allowSet, snapshot, policy);
    }

    /**
     * Steps 1–6 failed against E(r). If the name evidently means a REAL catalog model, that is a
     * permission or capability event, never availability: DENIED (403) when the target is outside
     * A\*; NO_CAPABLE (400, named) when it is an ALLOWED model that fails requires(r) — the
     * caller's request shape is the problem, not permissions. Otherwise: the UNRESOLVABLE flow.
     */
    private ResolutionOutcome deniedOrStrict(String requested, Requirements requirements,
                                             Set<String> eligible, EffectiveAllowSet allowSet,
                                             RegistrySnapshot snapshot, ResolutionPolicy policy) {
        String catalogModel = resolveAgainstCatalog(requested, snapshot, policy);
        if (catalogModel != null) {
            if (allowSet.contains(catalogModel)) {
                // ∈ A* but ∉ E(r) (else the ladder would have hit): capability-denied, always 400
                // (D-S3-4: substitute never applies — serving a model that cannot process the
                // request's content is a correctness violation, not an availability feature).
                RegistrySnapshot.ModelEntry entry = snapshot.models().get(catalogModel);
                List<String> missing = entry == null ? List.of("unknown")
                        : entry.capabilityVector().missing(requirements);
                return new ResolutionOutcome.NoCapable(missing, catalogModel,
                        new Disclosure(requested, catalogModel, List.of()));
            }
            if (policy.onDenied() == ResolutionPolicy.OnDenied.SUBSTITUTE) {
                // Explicit opt-in: the permission signal is deliberately traded for availability.
                return unresolvableFlow(requested, requirements, eligible, allowSet, snapshot,
                        policy, Reason.SUBSTITUTED);
            }
            return new ResolutionOutcome.Denied(requested, catalogModel,
                    new Disclosure(requested, null, List.of()));
        }
        return unresolvableFlow(requested, requirements, eligible, allowSet, snapshot, policy,
                Reason.FALLBACK);
    }

    /** REQ-S3-06: UNRESOLVABLE ≡ BLANK under the default mode; 400 under the strict modes. */
    private ResolutionOutcome unresolvableFlow(String requested, Requirements requirements,
                                               Set<String> eligible, EffectiveAllowSet allowSet,
                                               RegistrySnapshot snapshot, ResolutionPolicy policy,
                                               Reason entryReason) {
        if (policy.unknownModel() != ResolutionPolicy.UnknownModel.FALLBACK_TO_ALLOWED) {
            return new ResolutionOutcome.UnservableStrict(requested,
                    new Disclosure(requested, null, List.of()));
        }
        return blankFlow(new RawModel(requested, null, null), requirements, eligible, allowSet,
                snapshot, policy, requested, List.of(entryReason));
    }

    // ── the blank flow (REQ-S3-07, ordered; never 400 while E(r) ≠ ∅) ─────────

    private ResolutionOutcome blankFlow(RawModel raw, Requirements requirements,
                                        Set<String> eligible, EffectiveAllowSet allowSet,
                                        RegistrySnapshot snapshot, ResolutionPolicy policy,
                                        String requested, List<Reason> chainPrefix) {
        if (eligible.isEmpty()) {
            // REQ-S3-08: A* non-empty (stage-2 precondition) but nothing satisfies requires(r).
            List<String> missing = missingAcross(allowSet, snapshot, requirements);
            return new ResolutionOutcome.NoCapable(missing, null,
                    new Disclosure(requested, null, chainPrefix));
        }
        ChatCompletionRequest body = raw.body();

        // (a) key default — iff ∈ E(r) (a text-only default is SKIPPED for a vision request).
        String keyDefault = raw.keyDefault();
        if (keyDefault != null && !keyDefault.isBlank()) {
            String concrete = snapshot.resolve(keyDefault.strip());   // alias-tolerant, one hop
            if (eligible.contains(concrete)) {
                return new ResolutionOutcome.Target(concrete, Reason.DEFAULT,
                        new Disclosure(requested, concrete, chain(chainPrefix, Reason.DEFAULT)));
            }
            log.debug("key default '{}' skipped: not in E(r) for this request (incapable or "
                    + "not allowed)", keyDefault);
        }
        // (b) semantic routing over E(r) (existing description-embedding match, candidates ∩ E(r)).
        if (semanticGroupRouter != null && body != null && body.messages() != null) {
            Optional<SemanticGroupRouter.SemanticMatch> match =
                    semanticGroupRouter.resolveGroup(body.messages());
            if (match.isPresent()) {
                List<String> members = expandGroup(match.get().groupName(), eligible);
                if (!members.isEmpty()) {
                    return new ResolutionOutcome.RouteSet(match.get().groupName(), members,
                            Reason.SEMANTIC,
                            new Disclosure(requested, match.get().groupName(),
                                    chain(chainPrefix, Reason.SEMANTIC)),
                            match.get().score());
                }
            }
        }
        // (c) tier smart routing over E(r) — the X-Routing-Mode header outranks profile inference
        //     (D-S3-2, ruled: per-request intent wins WITHIN E(r); it cannot escape the set).
        //     A tier may name a GROUP (expanded ∩ E(r)) or a CONCRETE model (the estate's
        //     default-tier=gpt-4o-mini shape) — both honored, both inside E(r).
        if (routing.smartRoutingEnabled() && body != null) {
            RoutingMode mode = RoutingMode.parse(policy.routingModeHeader());
            if (mode == null) {
                mode = RequestProfile.of(body).suggestedMode();
            }
            String tier = routing.tierFor(mode);
            if (tier != null) {
                List<String> members = expandGroup(tier, eligible);
                if (!members.isEmpty()) {
                    return new ResolutionOutcome.RouteSet(tier, members, Reason.SMART,
                            new Disclosure(requested, tier, chain(chainPrefix, Reason.SMART)));
                }
                if (eligible.contains(tier)) {
                    return new ResolutionOutcome.Target(tier, Reason.SMART,
                            new Disclosure(requested, tier, chain(chainPrefix, Reason.SMART)));
                }
            }
        }
        // (d) cheapest member of E(r) — the safety net that makes "never 400 while E(r) ≠ ∅" true.
        String cheapest = cheapestOf(eligible, snapshot);
        return new ResolutionOutcome.Target(cheapest, Reason.SMART,
                new Disclosure(requested, cheapest, chain(chainPrefix, Reason.SMART)));
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    private static ResolutionOutcome.Target target(String model, Reason reason, String requested) {
        return new ResolutionOutcome.Target(model, reason,
                new Disclosure(requested, model, List.of(reason)));
    }

    private static List<Reason> chain(List<Reason> prefix, Reason last) {
        List<Reason> chain = new ArrayList<>(prefix);
        chain.add(last);
        return List.copyOf(chain);
    }

    /**
     * The requested name's one-hop successor when the name — canonical id OR alias — is a RETIRED
     * catalog model.
     *
     * <p>N-1: this used to read {@code snapshot.models().get(requested)} RAW, while every other
     * lifecycle read goes through the alias-resolving {@link RegistrySnapshot#entry}. The result was
     * the same retired model producing two different outcomes depending only on which NAME the caller
     * used: the canonical id redirected to the successor, its alias fell through to a 403 (whose
     * message even alias-resolved — the ladder knew the alias, the redirect didn't). {@code entry()}
     * is exactly {@code models.get(resolve(idOrAlias))}, so this reuses the ONE alias resolution
     * rather than duplicating it. No over-redirect is possible: an alias of an ACTIVE model resolves
     * at ladder step 2 before this runs, and a non-RETIRED entry returns null here regardless.
     */
    private static String successorOf(String requested, RegistrySnapshot snapshot) {
        RegistrySnapshot.ModelEntry entry = snapshot.entry(requested);
        if (entry == null || entry.lifecycle() != Lifecycle.RETIRED) {
            return null;
        }
        return entry.successorModel();
    }

    private static String normalize(String s) {
        return s.strip().toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
    }

    /** Longest member of {@code ids} that prefixes {@code requested} at a {@code -}/{@code .} boundary. */
    private static String longestPrefixIn(String requested, Set<String> ids) {
        String best = null;
        for (String id : ids) {
            if (requested.length() > id.length() && requested.startsWith(id)) {
                char boundary = requested.charAt(id.length());
                if ((boundary == '-' || boundary == '.')
                        && (best == null || id.length() > best.length())) {
                    best = id;
                }
            }
        }
        return best;
    }

    /** A group's member models ∩ E(r), preserving the group's configured candidate order. */
    private List<String> expandGroup(String groupName, Set<String> eligible) {
        return candidateResolver.resolve(groupName)
                .map(group -> group.candidates().stream()
                        .map(c -> c.model())
                        .distinct()
                        .filter(eligible::contains)
                        .toList())
                .orElse(List.of());
    }

    /**
     * The GLOBAL-catalog resolution used ONLY for DENIED evidence (REQ-S3-05): exact → alias →
     * successor-redirect → normalized → prefix, over every snapshot model. Mode-consistent: under
     * {@code reject}, only exact intent is "evident".
     */
    private String resolveAgainstCatalog(String requested, RegistrySnapshot snapshot,
                                         ResolutionPolicy policy) {
        if (snapshot.models().containsKey(requested)) {
            return requested;
        }
        if (policy.unknownModel() == ResolutionPolicy.UnknownModel.REJECT) {
            return null;
        }
        String aliased = snapshot.aliases().get(requested);
        if (aliased != null && snapshot.models().containsKey(aliased)) {
            return aliased;
        }
        String successor = successorOf(requested, snapshot);
        if (successor != null && snapshot.models().containsKey(successor)) {
            return successor;
        }
        String normalized = normalize(requested);
        if (!normalized.equals(requested)) {
            for (String id : snapshot.models().keySet()) {
                if (normalize(id).equals(normalized)) {
                    return id;
                }
            }
        }
        return longestPrefixIn(requested, snapshot.models().keySet());
    }

    /** Cheapest by (input+output) per-1k rates; unpriced counts as zero; ties break lexically —
     *  deterministic (REQ-S3-09). */
    private static String cheapestOf(Set<String> eligible, RegistrySnapshot snapshot) {
        String best = null;
        BigDecimal bestRate = null;
        for (String id : eligible) {                       // LinkedHashSet over TreeMap = sorted
            RegistrySnapshot.ModelEntry e = snapshot.models().get(id);
            BigDecimal rate = (e == null) ? BigDecimal.ZERO
                    : nz(e.inputPer1k()).add(nz(e.outputPer1k()));
            if (bestRate == null || rate.compareTo(bestRate) < 0) {
                best = id;
                bestRate = rate;
            }
        }
        return best;
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static List<String> missingAcross(EffectiveAllowSet allowSet, RegistrySnapshot snapshot,
                                              Requirements requirements) {
        LinkedHashSet<String> missing = new LinkedHashSet<>();
        for (String id : allowSet.modelIds()) {
            RegistrySnapshot.ModelEntry entry = snapshot.models().get(id);
            if (entry != null) {
                missing.addAll(entry.capabilityVector().missing(requirements));
            }
        }
        return missing.isEmpty() ? List.of("unknown") : List.copyOf(missing);
    }

    /** Counts one kept outcome on {@code pointsman_resolution_total} (closed enums). */
    public void record(ResolutionOutcome outcome) {
        String kind = switch (outcome) {
            case ResolutionOutcome.Target t -> "target";
            case ResolutionOutcome.RouteSet r -> "route_set";
            case ResolutionOutcome.Denied d -> "denied";
            case ResolutionOutcome.NoCapable n -> "no_capable";
            case ResolutionOutcome.UnservableStrict u -> "unservable_strict";
        };
        String reason = outcome instanceof ResolutionOutcome.Target t ? t.reason().name()
                : outcome instanceof ResolutionOutcome.RouteSet r ? r.reason().name()
                : "none";
        Counter.builder("pointsman_resolution_total")
                .tag("outcome", kind)
                .tag("reason", reason.toLowerCase(Locale.ROOT))
                .description("resolution outcomes by kind and reason (closed enums)")
                .register(meters)
                .increment();
    }
}
