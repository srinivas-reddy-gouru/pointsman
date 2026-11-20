package dev.pointsman.gateway.pipeline;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.exception.MissingModelException;
import dev.pointsman.gateway.exception.ModelAccessDeniedException;
import dev.pointsman.gateway.exception.NoCapableModelException;
import dev.pointsman.gateway.identity.AllowSetShadow;
import dev.pointsman.gateway.identity.EffectiveAllowSet;
import dev.pointsman.gateway.identity.EffectiveAllowSetCalculator;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.observability.CachePricingObserver;
import dev.pointsman.gateway.observability.GatewayTracing;
import dev.pointsman.gateway.ratelimit.AffordabilityFilter;
import dev.pointsman.gateway.ratelimit.BudgetGate;
import dev.pointsman.gateway.ratelimit.BudgetOracle;
import dev.pointsman.gateway.ratelimit.ConcurrencyDimension;
import dev.pointsman.gateway.ratelimit.ConcurrencySlot;
import dev.pointsman.gateway.ratelimit.LimitRuleEngine;
import dev.pointsman.gateway.ratelimit.RateLimitDeniedException;
import dev.pointsman.gateway.ratelimit.RequestBudgetGate;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.ModelResolver;
import dev.pointsman.gateway.routing.Requirements;
import dev.pointsman.gateway.routing.ResolutionOutcome;
import dev.pointsman.gateway.routing.ResolutionPolicy;
import dev.pointsman.gateway.routing.RoutingOutcome;
import dev.pointsman.gateway.tenancy.UsageRecorder;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;

/**
 * ADMISSION: the stage between an identified request and a routable one, and the settlement that
 * closes it. Scope path, A\*, resolution, the atomic reservation, the DEGRADE re-entry, the
 * concurrency slot, the throttle hold, the per-attempt budget gate - then reconcile-or-refund.
 *
 * <p>It lived as private method code inside {@code ChatCompletionsController} until this class
 * existed. Every collaborator it calls was already endpoint-agnostic and primitive-typed; the
 * SEQUENCE was not, and a second endpoint could only have had it by copying it. This is that
 * sequence, extracted unchanged, with the controller as its caller.
 *
 * <h2>It knows nothing about HTTP</h2>
 * {@code admit} takes no {@code HttpServletResponse} and writes no headers. Everything a caller
 * must disclose comes back as FACTS on the {@link Admission} - the remaining-limit figures, and
 * the degrade disclosure - and the caller renders them. A seam that wrote chat's headers would
 * grow a flag on its first reuse, and the header set is the caller's business by nature.
 *
 * <h2>The refund property (review finding 8.3), and why there are two catch sites</h2>
 * Every throw path that acquired something releases it, through ONE implementation that cannot
 * drift: {@link Admission#abandon()}. It is reached from two places, and it has to be. Throws
 * raised INSIDE {@code admit} after the reservation opens - a rule refusal, a concurrency denial,
 * a throttled refusal, and the three typed refusals a DEGRADE re-resolution can raise - happen
 * before any {@code Admission} exists for a caller to abandon, so this class releases what it
 * acquired before rethrowing. Throws raised AFTER {@code admit} returns are the caller's, through
 * the same single method. What 8.3 established is not one catch block; it is that no path which
 * acquired something can exit without releasing it, through an implementation there is only one
 * of. Both call sites are idempotent by the mechanism named on {@link Admission#abandon()}.
 */
@Component
public class RequestAdmission {

    private static final Logger log = LoggerFactory.getLogger(RequestAdmission.class);

    /**
     * Follow-up 3 (28 Sep 2026, Codex ruling on e5bf16e1): request attribute set when this request ended in a TYPED
     * journal-admission refusal ({@code UsageJournal.isAdmissionRefusal}) with no provider obligation of its own - no
     * upstream bill, nothing settled. Its optional failure-ledger row is then SKIPPED: that row would be a new journal
     * identity that could be admitted into the saturated journal and hold the refusal (or the stream's settlement) until
     * storage recovers, and the refusal is already proven by the response id and the RELEASED reservations. The response,
     * the reservation release (abandon), the slot release, the id header and the metrics are unchanged. Such refusals
     * intentionally have NO usage-ledger row.
     */
    public static final String CLEAN_JOURNAL_REFUSAL_ATTRIBUTE = "pointsman.cleanJournalRefusal";
    public static final String CLEAN_JOURNAL_REFUSAL_REASON_ATTRIBUTE = "pointsman.cleanJournalRefusalReason";

    /** Fast-refusal (9 Nov 2026, 0b-3 T0/T1 finding): a typed pre-send refusal with no provider obligation of its own.
     *  Two kinds today: the journal's admission refusal ({@link dev.pointsman.gateway.tenancy.UsageJournal#isAdmissionRefusal})
     *  and the reservation manifest's ({@link dev.pointsman.gateway.exception.AdmissionUnrecordedException}: reserved,
     *  but ADMITTED could not be recorded; thrown in reserve() before any dispatch). Both leave nothing billed upstream;
     *  for both the optional failure-ledger row would be a NEW journal identity that, while storage is stalled, is
     *  admitted and holds the 503 until the device returns (stages 141/145: the reply trailed the refusal by 2.3 s median).
     *  The caller still guards with {@code !upstream()} / {@code !isSettled()}. */
    public static boolean isCleanPreSendRefusal(Throwable e) {
        return dev.pointsman.gateway.tenancy.UsageJournal.isAdmissionRefusal(e)
                || e instanceof dev.pointsman.gateway.exception.AdmissionUnrecordedException;
    }

    /** The closed reason recorded with a clean pre-send refusal: the journal's own reason, or {@code manifest_unrecorded}. */
    public static String cleanPreSendRefusalReason(Throwable e) {
        if (e instanceof dev.pointsman.gateway.exception.AdmissionUnrecordedException) return "manifest_unrecorded";
        return dev.pointsman.gateway.tenancy.UsageJournal.admissionRefusalReason(e);
    }

    /** Request attribute set once a request that left by throwing has ALREADY settled what the
     *  provider billed ({@link Admission#settleBilled}), so the exception handler's failure-row
     *  hook does not add a zero row on top of it. One row per request, as the accounting gate pins. */
    public static final String SETTLED_ATTRIBUTE = "pointsman.admission.settled";

    /** N5: the request's {@code RoutingOutcome.Capture}, so a failure row can name the deployment a send last went to
     *  (null provider when none was dispatched) instead of the registry's owner of the requested model. */
    public static final String CAPTURE_ATTRIBUTE = "pointsman.routing.capture";

    public String configuredBudgetFailureMode() { return budgetFailureMode.name(); }

    private final EffectiveAllowSetCalculator allowSetCalculator;
    private final AllowSetShadow allowSetShadow;
    private final ModelResolver modelResolver;
    private final ModelRegistry modelRegistry;
    private final LimitRuleEngine limitRuleEngine;

    /** R9: the budget's posture when spend cannot be proved during a counter-store outage. */
    private final dev.pointsman.gateway.ratelimit.BudgetFailureMode budgetFailureMode;

    /** Bounds concurrent ledger reads gateway-wide while the counter store is errored and failure-mode is allow (see
     *  RequestBudgetGate#failClosedAdmit and {@link #advisoryBalance}). Replaced by the configured size at startup. */
    private java.util.concurrent.Semaphore ledgerFallbackReads =
            new java.util.concurrent.Semaphore(dev.pointsman.gateway.ratelimit.RequestBudgetGate.DEFAULT_LEDGER_FALLBACK_READS);

    @org.springframework.beans.factory.annotation.Autowired
    void setLedgerFallbackMaxConcurrent(@Value("${pointsman.budget.ledger-fallback-max-concurrent:4}") int permits) {
        if (permits < 1) {
            throw new IllegalArgumentException("pointsman.budget.ledger-fallback-max-concurrent must be positive");
        }
        this.ledgerFallbackReads = new java.util.concurrent.Semaphore(permits);
    }
    private final ObjectProvider<ConcurrencyDimension> concurrencyDimension;
    private final ObjectProvider<BudgetOracle> budgetOracle;
    private final ObjectProvider<dev.pointsman.gateway.redis.RedisScriptExecutor> redisExecutor;
    private final AffordabilityFilter affordabilityFilter;
    private final UsageRecorder usageRecorder;
    private final CachePricingObserver cachePricingObserver;
    private final MeterRegistry meters;
    private final GatewayTracing tracing;
    private final boolean treeDecides;
    private final ResolutionPolicy.UnknownModel globalUnknownModel;
    private final ResolutionPolicy.OmittedModel globalOmittedModel;
    private final ResolutionPolicy.OnDenied globalOnDenied;
    private final BigDecimal pricePer1kTokens;

    /**
     * Whether a route key names a quality-guarded group (review 07, R6). Absent - the quality feature off, or a slice
     * that does not wire it - nothing is a quality group and DEGRADE behaves exactly as it always has.
     */
    private volatile java.util.function.Predicate<String> qualityGroup = k -> false;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setQualityGroups(dev.pointsman.gateway.quality.routing.QualityServeDisclosure quality) {
        this.qualityGroup = quality == null ? k -> false : quality::governs;
    }

    public RequestAdmission(EffectiveAllowSetCalculator allowSetCalculator,
                            AllowSetShadow allowSetShadow,
                            ModelResolver modelResolver,
                            ModelRegistry modelRegistry,
                            LimitRuleEngine limitRuleEngine,
                            ObjectProvider<ConcurrencyDimension> concurrencyDimension,
                            ObjectProvider<BudgetOracle> budgetOracle,
                            ObjectProvider<dev.pointsman.gateway.redis.RedisScriptExecutor> redisExecutor,
                            AffordabilityFilter affordabilityFilter,
                            UsageRecorder usageRecorder,
                            CachePricingObserver cachePricingObserver,
                            MeterRegistry meters,
                            GatewayTracing tracing,
                            @Value("${pointsman.datapath.tree.enabled:false}") boolean treeDecides,
                            // No literal default in these two placeholders on purpose: the shipped
                            // default lives once, on the enum, and a blank or absent property
                            // parses to it (Phase 1, one truth).
                            @Value("${pointsman.resolution.unknown-model:}") String unknownModel,
                            @Value("${pointsman.resolution.on-denied:}") String onDenied,
                            // What a request with NO model gets: route (fail safe, the blank flow) or refuse (fail
                            // fast, 400 model_required). Blank = route; an unknown value refuses the boot.
                            @Value("${pointsman.resolution.omitted-model:}") String omittedModel,
                            @Value("${pointsman.ratelimit.budget.price-per-1k-tokens:0.0}") BigDecimal pricePer1kTokens,
                            // R9 (September 2026 review, G10): what the budget does when the
                            // counter store is down and an applicable cap cannot be proved from
                            // the ledger. Blank parses to the enum's shipped default, DENY, so the
                            // default lives once. UNLIKE the two placeholders above, a value that
                            // is not a member REFUSES THE BOOT rather than falling back: this one
                            // decides whether money is protected during an outage, and an
                            // operator who typed "denied" must not silently get "allow"'s
                            // behaviour under a name they believe means the opposite.
                            @Value("${pointsman.budget.failure-mode:}") String budgetFailureMode) {
        this.budgetFailureMode = parseFailureMode(budgetFailureMode);
        this.allowSetCalculator = allowSetCalculator;
        this.allowSetShadow = allowSetShadow;
        this.modelResolver = modelResolver;
        this.modelRegistry = modelRegistry;
        this.limitRuleEngine = limitRuleEngine;
        this.concurrencyDimension = concurrencyDimension;
        this.budgetOracle = budgetOracle;
        this.redisExecutor = redisExecutor;
        this.affordabilityFilter = affordabilityFilter;
        this.usageRecorder = usageRecorder;
        this.cachePricingObserver = cachePricingObserver;
        this.meters = meters;
        this.tracing = tracing;
        this.treeDecides = treeDecides;
        this.globalUnknownModel = ResolutionPolicy.UnknownModel.parse(unknownModel,
                ResolutionPolicy.UnknownModel.DEFAULT);
        this.globalOnDenied = ResolutionPolicy.OnDenied.parse(onDenied,
                ResolutionPolicy.OnDenied.DEFAULT);
        this.globalOmittedModel = ResolutionPolicy.OmittedModel.parse(omittedModel);
        this.pricePer1kTokens = pricePer1kTokens;
    }

    /**
     * The gateway-wide resolution settings this admission applies (pointsman.resolution.*), parsed once in the
     * constructor above. The admin read of a key's resolution shows these as the "gateway setting" source, so the page
     * reports exactly what the request path uses rather than re-reading configuration.
     */
    public ResolutionPolicy gatewayResolution() {
        return new ResolutionPolicy(globalUnknownModel, globalOnDenied, null, globalOmittedModel);
    }

    /*
     * ── EXACT-TOKENIZER MODE: RESOLVE THE AUTHORISED ROUTE BEFORE COUNTING (batch 53, A2) ─────────────────────────
     *
     * THE ORDER THAT WAS WRONG. ChatCompletionsController.handle -> RequirementsExtractor.extract(request) ->
     * TokenEstimator.promptEstimate(request) -> (tokenizer mode) tokenizedPrompt -> encodingsFor(request.model()):
     * the RAW requested name looked up as a model row, else as a routing group. Only THEN admit() -> A* (allow set,
     * EffectiveAllowSetCalculator) -> ResolutionPolicy.effective (global pointsman.resolution.* overridden by the
     * key's unknown_model / on_denied; default_model rides IdentityBundle.defaultModel) -> ModelResolver.resolve
     * (the ladder, the DENIED / strict exits and the blank flow - key default, semantic, smart tier, cheapest of
     * E(r)) -> a ResolutionOutcome (Target model id, or RouteSet over a group/tier) whose route key is what every
     * later stage reads -> reservation (LimitRuleEngine.attempt) -> ModelRouter (strategy: bandit sampling, the
     * quality constraint, session affinity) -> FallbackLadder, which tests every rung with
     * PipelineContext.violation (A*, lifecycle, requires(r) and the context fit at requires(r).contextFloor()).
     * So a name the documented policy resolves - unknown or omitted under fallback-to-allowed, a key default, a
     * prefix or normalised name - was refused by the COUNTER with 400 unsupported_request_control before the
     * policy ever ran. Estimate mode never asked the name and was right.
     *
     * THE FLOW NOW (tokenizer mode only; estimate mode passes no TokenEstimator.Counting and is the old single pass).
     * 1. DETERMINISTIC AUTHORISED RESOLUTION FIRST. Inside the resolve span, on the ONE pinned snapshot, A* and the
     *    effective policy: resolve with requires(r) counted at a zero floor. ModelResolver is a pure function (no
     *    clock, no randomness, no I/O but the deterministic semantic matcher), so this is not a selection: no
     *    provider call, no reservation, no strategy, no quality decision, no learner. Refusals it reaches - DENIED
     *    (403 model_not_allowed), strict modes (400 model_unresolvable), capability - leave here, uncounted. A name
     *    outside the allow set is therefore never tokenized, let alone dispatched.
     * 2. COUNT THE ROUTE KEY IT REACHED with the encodings of that key's rows: a model's declared token_encoding,
     *    or every candidate row of a group (the existing group rule: the largest count wins). Any such row without a
     *    supported encoding is the explicit 400 unsupported_request_control, as before. TokenizerAdmission bounds
     *    every tokenization; counts are memoised per encoding, so the loop below never tokenizes the same text with
     *    the same table twice.
     * 3. RE-RESOLVE WITH THE REAL FLOOR. The floor narrows E(r) (a key default whose window is too small is
     *    skipped by the blank flow exactly as in estimate mode). If the outcome's route key was already counted, the
     *    count holds for it and we stop; otherwise its encodings join the counted set, the floor is the largest
     *    count over the set, and we resolve again. The floor only grows when a NEW encoding joins, and only two are
     *    supported, so this ends within a few rounds; a defensive bound refuses with the same 400 if it ever does
     *    not. The final outcome is what resolution would have chosen had the count been known up front.
     * 4. THE SERVING CANDIDATE, NOT THE INITIAL TARGET. requires(r) now carries the encodings it was counted with.
     *    PipelineContext.violation - the predicate CapabilityFilter, every FallbackLadder rung, the cascade's
     *    escalation and Gate 2 share - excludes, in tokenizer mode, a model whose declared encoding is not one of
     *    them: its context fit and its reservation were never computed with its table. A context window too small
     *    for the counted floor was already excluded there, rung by rung; that is unchanged. A DEGRADE substitute
     *    whose encodings were not counted is refused explicitly (the catch refunds the reservation).
     * Nothing here widens eligibility: every candidate is drawn from E(r) by the unchanged resolver, the allow set
     * and the policy precedence are read once, and a quality group's route key is still the group (invariants 8, 9).
     */

    /**
     * Admit one request, or refuse it.
     *
     * <p>{@code requirements} arrives finished: chat extracts them from its body, and a second
     * endpoint builds its own, so the extraction is the caller's and never this seam's. The
     * estimates arrive as longs for the same reason - they are derived from a body this class
     * does not have. {@code tenantId} is the caller's ONE scope value for the request (an
     * anonymous one carries a per-request salt, so deriving it twice would produce two).
     *
     * @throws RuntimeException a typed refusal; anything acquired before the throw is released
     */
    public Admission admit(IdentityBundle bundle, String tenantId, String requestedModel,
                           Requirements requirements, long estPrompt, long estOutput,
                           String sessionId, String routingModeHeader,
                           ChatCompletionRequest resolutionBody, DegradeDisclosure onDegrade) {
        return admit(bundle, tenantId, requestedModel, requirements, estPrompt, estOutput, sessionId,
                routingModeHeader, resolutionBody, onDegrade, null);
    }

    /**
     * Admit one request whose prompt count depends on what it resolves to (exact-tokenizer mode; see the design note
     * above). {@code intake} arrives with the prompt NOT yet counted; {@code counting} counts the authorised route the
     * resolver reaches, and the returned {@link Admission#requirements()} carry the count admission reserved with. A
     * null {@code counting} is the single-pass estimate-mode admission, exactly as before: {@code intake} and
     * {@code intakePrompt} are then the counted requirements and prompt.
     */
    public Admission admit(IdentityBundle bundle, String tenantId, String requestedModel,
                           Requirements intake, long intakePrompt, long estOutput,
                           String sessionId, String routingModeHeader,
                           ChatCompletionRequest resolutionBody, DegradeDisclosure onDegrade,
                           dev.pointsman.gateway.ratelimit.TokenEstimator.Counting counting) {
        // ── Stage 1: identity (the scope chain feeds A*) ──────────────────────────
        // ONE derivation, two consumers: observe() counts tenant-less resolutions (no_path - the
        // arc's steering number) and returns the derivation guardrail resolution walks - never a
        // second derivation. Zero queries by construction. A null return (derivation failure,
        // counted as error) means resolve by string - the way the request always has.
        dev.pointsman.gateway.core.shadow.ScopePathShadow.Derived derived =
                dev.pointsman.gateway.core.shadow.ScopePathShadow.observe(meters,
                        bundle == null ? null : bundle.appId(), bundle == null ? null : bundle.orgId());
        // Arc D step 4, the flip's PATH half: with the flag on, the request's path is LOADED
        // from the credential's stored scope (V26) - the only way an AUTHORED deep scope can
        // appear on live traffic - and the derivation stays as the counted fallback: an
        // unprojected scope or a pre-flip L2 bundle degrades to today's derivation, never to
        // an error, and the counter says how often (the flip doctrine: counted, not silent).
        final dev.pointsman.gateway.core.scope.ScopePath scopePath = resolveRequestPath(bundle, derived);
        // A null bundle (security-less test contexts) gets the all-INHERIT chain: "no key" never
        // means "no filter" (REQ-S3-12). Derived here rather than passed, so the chain A* is
        // composed from and the default model resolution reads are ONE fact, not two.
        IdentityBundle chain = bundle != null
                ? bundle : IdentityBundle.allInherit(null, true, IdentityBundle.Limits.NONE);
        // Arc D step 3: the tree-side composition beside the four-level intersection - counts
        // and names disagreements, never affects the answer.
        allowSetShadow.observe(meters, bundle, scopePath);

        // ── Stages 2+3 inside the RESOLVE span (O-1, G-A): ONE pinned snapshot → A* → requires(r) →
        // resolution over E(r) (Gate 1). The span carries the requested→resolved story and its reason;
        // a DENIED/NO_CAPABLE outcome error-marks it (tracing.in marks + rethrows) so the 403/400 is
        // legible in the trace. REQ-S2-01 unchanged: every decision reads THIS snapshot ─────────────
        record ResolvedStages(RegistrySnapshot snapshot, EffectiveAllowSet allowSet,
                              ResolutionOutcome outcome, String routeKey, Requirements requirements) { }
        ResolvedStages stages = tracing.in("model.resolve", span -> {
            GatewayTracing.tag(span, "gen_ai.request.model", requestedModel);
            RegistrySnapshot snapshot = modelRegistry.snapshot();
            EffectiveAllowSet allowSet = effectiveAllowSet(chain, scopePath, snapshot);
            GatewayTracing.event(span, "allowset.computed",
                    "pointsman.allowset.size", Integer.toString(allowSet.size()));
            if (allowSet.isEmpty()) {
                GatewayTracing.tag(span, "pointsman.resolution.reason", "denied");
                throw allowSetExhausted(allowSet, tenantId);   // 403, two flavors (REQ-S2-06)
            }
            ResolutionPolicy policy = ResolutionPolicy.effective(
                    globalUnknownModel, globalOnDenied, globalOmittedModel, bundle, routingModeHeader);
            // THE BODY IS CARRIED, NEVER READ HERE, and it is not optional. RawModel tolerates a
            // null without throwing, which is what made passing one look safe - but the resolver's
            // two BLANK-MODEL rungs both guard on it: the semantic rung reads its messages, and
            // the smart-tier rung profiles it. A null therefore does not "skip a body nobody
            // needs"; it silently switches off semantic routing and smart tier selection for every
            // request that names no model. Caught by ResolutionSeamTest when this class first ran
            // the estate. The type is chat's because those rungs are chat's; this class only hands
            // it over. An endpoint with no such body passes null, which disables rungs that would
            // have nothing to read anyway.
            ModelResolver.RawModel raw =
                    new ModelResolver.RawModel(requestedModel, chain.defaultModel(), resolutionBody);
            ResolutionOutcome outcome;
            Requirements counted;
            if (counting == null) {
                outcome = modelResolver.resolve(raw, intake, allowSet, snapshot, policy);
                counted = intake;
            } else {
                CountedResolution settled = resolveCounted(raw, intake, allowSet, snapshot, policy, counting);
                outcome = settled.outcome();
                counted = settled.requirements();
            }
            GatewayTracing.event(span, "capability.filtered",
                    "pointsman.requires", requiresSummary(counted),
                    "pointsman.eligible.size", Integer.toString(eligibleSize(outcome)));
            String routeKey = routeKeyOf(outcome, allowSet, span);
            // O-2 duplicate collapse: ONE name for the resolved model everywhere.
            GatewayTracing.tag(span, "pointsman.model.resolved", routeKey);
            GatewayTracing.tag(span, "pointsman.resolution.reason",
                    outcome instanceof ResolutionOutcome.Target t
                            ? t.reason().name().toLowerCase(Locale.ROOT)
                            : ((ResolutionOutcome.RouteSet) outcome).reason().name().toLowerCase(Locale.ROOT));
            if (outcome.disclosure().reasonChain().contains(ResolutionOutcome.Reason.REDIRECT)) {
                GatewayTracing.event(span, "lifecycle.redirect",
                        "pointsman.lifecycle.from", outcome.disclosure().requested(),
                        "pointsman.lifecycle.to", outcome.disclosure().resolved());
            }
            GatewayTracing.event(span, "resolved");
            return new ResolvedStages(snapshot, allowSet, outcome, routeKey, counted);
        });
        // What admission reserves with: the intake count in estimate mode, the resolved route's count in tokenizer mode.
        final Requirements requirements = stages.requirements();
        final long estPrompt = counting == null ? intakePrompt : requirements.contextFloor();
        RegistrySnapshot snapshot = stages.snapshot();
        EffectiveAllowSet allowSet = stages.allowSet();
        ResolutionOutcome outcome = stages.outcome();
        String routeKey = stages.routeKey();   // re-bound if a DEGRADE rule substitutes below
        // The pre-degrade outcome, kept because DISCLOSURE IS TWO EMISSIONS: the caller renders
        // resolution first from what the request resolved to, then again from the substitute. A
        // degrade from a semantic route set sets headers the substitute's outcome does not, and
        // an HTTP response keeps a header once set - so collapsing the two would silently drop
        // them. The seam carries both facts; the caller renders both.
        final ResolutionOutcome resolved = outcome;

        // ── Stage 4: admission. Pricing binds to the RESOLVED id (REQ-S3-11) — a typo'd or alias
        // name cannot escape its target's price — and counters partition by (scope, model, type).
        // With Redis disabled the gateway bean is absent: rate limits are skipped (dev / H2).
        ConcurrencySlot slot = null;
        BigDecimal estCost = costOf(routeKey, estPrompt, estOutput);
        // THE RULES DECIDE: one atomic reservation over every rule counter this request touches,
        // and its verdict IS admission. A RULE CAN NAME A MODEL: the engine matches against the
        // RESOLVED model, never the requested name - the same ruling REQ-S3-11 made for pricing.
        // A RouteSet has no single resolved model at decision time; those requests carry no model
        // attribute (the absent-attribute ruling), and per-arm governance belongs to the ladder.
        // Priced as its own stage: the reservation is one atomic multi-counter write to the shared
        // store and it sits on the request path, but it had no seam - so it was time inside the
        // dispatch bucket that no number accounted for.
        final ResolutionOutcome reserveOutcome = outcome;
        final String reserveRouteKey = routeKey;
        // gb1 (12 Nov 2026): a ROUTE SET is priced at its members, not at its name. The name's price was the flat
        // fallback (zero by default), so a capped key's group request reserved nothing against its spend cap and the
        // first call reached a provider (bandit-support-20261111, twice on defaults). See groupPriceLevels.
        final List<BigDecimal> levels = groupPriceLevels(outcome, requirements, snapshot, estPrompt, estOutput, estCost);
        final BigDecimal reserveCost = levels.isEmpty() ? estCost : levels.get(0);   // estCost is reassigned by the degrade re-entry
        LimitRuleEngine.Count ruleCount;
        BigDecimal groupBound = null;
        if (levels.isEmpty()) {
            ruleCount = tracing.in("ratelimit.reserve", span ->
                    limitRuleEngine.attempt(bundle, scopePath,
                            estPrompt + estOutput, reserveCost,
                            reserveOutcome instanceof ResolutionOutcome.Target ? reserveRouteKey : null,
                            null, sessionId));
        } else {
            PricedCount priced = reserveAtPriceLevels(levels, bundle, scopePath, estPrompt + estOutput, null, sessionId,
                    "ratelimit.reserve");
            ruleCount = priced.count();
            groupBound = priced.bound();
        }
        estCost = levels.isEmpty() ? estCost : groupBound;
        // THE RESERVATION IS OPEN FROM HERE TO EVERY EXIT (review finding 8.3). Every throw
        // between here and the return must give back what it took; that is what this catch does,
        // through the one abandon() the caller also uses. One implementation, never one release
        // per site: a refusal added later is covered by construction.
        String degradedFrom = null;
        String degradedTo = null;
        boolean degradeExhausted = false;
        try {
            if (ruleCount.degradePending()) {
                // DEGRADE, the fourth rung: THE SUBSTITUTE RE-ENTERS THE DECISION - never a
                // variable swap. The rule's named target goes back through the SAME resolution
                // (the allow-set is enforced there, so a target outside the caller's allow-set
                // refuses exactly as if it had been requested - substitution cannot launder a
                // denied model) and the SAME admission (pricing and governance bind to what
                // actually serves - REQ-S3-11 in both directions). Single hop: the spent rule
                // counts on but fires never, and any OTHER degrade crossing on the re-entry
                // refuses (the engine converts it - degradeExhausted).
                //
                // DEGRADE IS AN ADMISSION-TIME DECISION: it changes which model the reservation is
                // held against, so it belongs here rather than beside this class.
                final String from = routeKey;
                final String target = ruleCount.degradeTo();
                // R6: a quality-guarded group's promise is "only evidence-qualified models, else its declared baseline".
                // A rule's substitute is chosen by a limit, not by evidence, and the substitute route would carry none
                // of the group's constraint, cache bypass or disclosure - so the substitution is refused here, before it
                // is resolved, reserved or dispatched. The catch below returns what admission took.
                if (qualityGroup.test(from)) {
                    throw new dev.pointsman.gateway.exception.QualityPolicyUnavailableException(from,
                            "degrade_leaves_quality_contract");
                }
                java.util.UUID spentRule = ruleCount.degradeRuleId();
                ResolutionOutcome substituted = tracing.in("model.resolve-degrade", span -> {
                    GatewayTracing.tag(span, "pointsman.degrade.from", from);
                    GatewayTracing.tag(span, "pointsman.degrade.to", target);
                    return modelResolver.resolve(
                            new ModelResolver.RawModel(target, chain.defaultModel(), resolutionBody),
                            requirements, allowSet, snapshot,
                            ResolutionPolicy.effective(globalUnknownModel, globalOnDenied, globalOmittedModel, bundle,
                                    routingModeHeader));
                });
                routeKey = routeKeyOf(substituted, allowSet, null);
                // Tokenizer mode: the substitute must be counted with its own table, like every other route. It was
                // resolved under the counted floor, but if its encodings are not the ones that floor was counted with,
                // neither the floor nor the reservation below holds for it: refused explicitly, before reserving
                // again (the catch below returns what the first reservation took).
                if (counting != null && !requirements.countedEncodings()
                        .containsAll(counting.encodingsOf(routeKey, snapshot))) {
                    throw new dev.pointsman.gateway.exception.UnsupportedRequestControlException("model",
                            "tokenizer mode cannot serve degrade target '" + routeKey + "': its token_encoding differs"
                                    + " from the encodings this request was counted with");
                }
                outcome = substituted;
                List<BigDecimal> degradeLevels = groupPriceLevels(substituted, requirements, snapshot, estPrompt, estOutput,
                        costOf(routeKey, estPrompt, estOutput));
                // The degrade re-entry reserves AGAIN, against the substitute's price. Its own
                // stage name for the same reason "resolve-degrade" has one: a request that
                // degraded pays this twice, and one bucket would hide the second.
                if (degradeLevels.isEmpty()) {
                    estCost = costOf(routeKey, estPrompt, estOutput);
                    groupBound = null;
                    final ResolutionOutcome degradeOutcome = substituted;
                    final String degradeRouteKey = routeKey;
                    final BigDecimal degradeCost = estCost;   // the substitute's price, not the pick's
                    ruleCount = tracing.in("ratelimit.reserve-degrade", span ->
                            limitRuleEngine.attempt(bundle, scopePath, estPrompt + estOutput, degradeCost,
                                    degradeOutcome instanceof ResolutionOutcome.Target ? degradeRouteKey : null,
                                    spentRule, sessionId));   // the substitute is still the same session
                } else {
                    // gb2: a substitute that is itself a route set descends its price levels exactly as the request's
                    // own route set does. gb1 reserved its dearest member only, so a balance covering only a cheaper
                    // member refused a request that member could serve. Single hop: every level carries the spent rule.
                    PricedCount priced = reserveAtPriceLevels(degradeLevels, bundle, scopePath, estPrompt + estOutput,
                            spentRule, sessionId, "ratelimit.reserve-degrade");
                    ruleCount = priced.count();
                    groupBound = priced.bound();
                    estCost = groupBound;
                }
                degradedFrom = from;
                degradedTo = routeKey;
                degradeExhausted = ruleCount.degradeExhausted();
                tracing.tagCurrent("pointsman.model.resolved", routeKey);
                // DISCLOSURE HAPPENS HERE, not on the way out, and the difference is not
                // cosmetic: a SECOND-HOP degrade is refused a few lines below, and a refusal
                // leaves by throwing - so a caller that rendered from the returned Admission
                // would never render at all on exactly the path whose disclosure matters most.
                // The seam still knows nothing about HTTP: it hands the caller the facts at the
                // moment they become true, and the caller decides what a header is.
                onDegrade.degraded(degradedFrom, degradedTo, degradeExhausted, substituted);
            }
            String ruleRefusal = ruleCount.wouldRefuse();
            if (ruleRefusal != null
                    && (ruleRefusal.startsWith("rpm:") || ruleRefusal.startsWith("tpm:")
                            || ruleRefusal.startsWith("session:"))) {
                // An rpm refusal suppresses the tokens header (the column never emitted it there);
                // a tpm refusal carries the requests remaining - the deciding counters' own
                // numbers. A "session:" refusal is a STANDING HALT (or the crossing that wrote
                // one): its retry hint is the remaining halt, so the caller learns when it ends.
                throw refusal(ruleRefusal, ruleCount);
            }
            if (bundle != null) {
                ConcurrencyDimension concurrency = concurrencyDimension.getIfAvailable();
                if (concurrency != null) {
                    ConcurrencySlot admitted = concurrency.admit(bundle, requestId());
                    if (!admitted.allowed()) {
                        throw new RateLimitDeniedException("concurrency", admitted.rejectedScope(),
                                ruleCount.rpmRemaining(), ruleCount.tpmRemaining());   // 429
                    }
                    slot = admitted;                              // released after the provider call
                }
                // THROTTLE'S HOLD HAPPENS HERE - inside the concurrency slot this request now
                // occupies, so held requests are bounded by the concurrency rung and back-pressure
                // COMPOSES; a queue in front of the counters would be a second admission mechanism
                // with a capacity nobody configured. Inert unless a throttle rule reported a wait.
                if (ruleCount.holdPending()) {
                    limitRuleEngine.settleHold(ruleCount);
                    String throttled = ruleCount.wouldRefuse();
                    if (throttled != null
                            && (throttled.startsWith("rpm:") || throttled.startsWith("tpm:"))) {
                        throw refusal(throttled, ruleCount);
                    }
                }
            }
            // ── S4: the per-attempt budget gate (REQ-S4-01/02). The reserve lives in the ladder;
            // this gate filters a RouteSet to the affordable subset and reserves per attempt
            // against the picked model's price. NONE without an identity or a live counter store.
            BudgetGate budgetGate = buildBudgetGate(bundle, requirements, snapshot, routeKey,
                    estPrompt, estOutput, ruleCount, outcome, scopePath, sessionId, groupBound);
            return new Admission(bundle, snapshot, allowSet, requirements, resolved, outcome,
                    routeKey, scopePath, ruleCount, slot, budgetGate,
                    degradedFrom, degradedTo, degradeExhausted);
        } catch (RuntimeException | Error e) {
            // The seam releases what the seam acquired: the caller has no Admission to abandon
            // for a throw raised in here. ONE implementation, reached from two places.
            Admission.refund(slot, ruleCount);
            throw e;
        }
    }

    /**
     * How a caller learns that a DEGRADE rule substituted the model, at the moment it happens.
     *
     * <p>Called from inside {@code admit}, before any refusal can throw. Disclosure is mandatory -
     * a silent substitution is a lie about what served - and a second-hop degrade both substitutes
     * AND refuses, so the only point at which every degrade can be disclosed is this one. A caller
     * that does nothing here ships a lie; that is the obligation this interface exists to name.
     */
    @FunctionalInterface
    public interface DegradeDisclosure {
        void degraded(String from, String to, boolean hopSpent, ResolutionOutcome substituted);
    }

    /** Resolutions before the count settles: the floor grows only when a new encoding joins, and two are
     *  supported, so the loop ends in at most four; the bound is defensive. */
    static final int MAX_COUNTING_ROUNDS = 4;

    private record CountedResolution(ResolutionOutcome outcome, Requirements requirements) { }

    /**
     * Exact-tokenizer mode, steps 1-3 of the design note above {@code admit}: resolve the AUTHORISED route with the
     * prompt uncounted, count the route it reached with that route's encodings, re-resolve under the real floor, and
     * stop when the outcome's route was already counted. Pure resolution plus counting on the pinned snapshot: no
     * provider call, no reservation, no strategy. A refusal outcome is returned as-is (uncounted) for
     * {@code routeKeyOf} to raise; a route with no supported encoding is the defined 400. Only the kept outcome is
     * recorded on the resolution metric.
     */
    private CountedResolution resolveCounted(ModelResolver.RawModel raw, Requirements intake,
                                             EffectiveAllowSet allowSet, RegistrySnapshot snapshot,
                                             ResolutionPolicy policy,
                                             dev.pointsman.gateway.ratelimit.TokenEstimator.Counting counting) {
        java.util.Set<String> counted = new java.util.TreeSet<>();
        Requirements current = intake.withCount(0L, java.util.Set.of());
        for (int round = 0; round < MAX_COUNTING_ROUNDS; round++) {
            ResolutionOutcome outcome = modelResolver.resolveUnrecorded(raw, current, allowSet, snapshot, policy);
            String routeKey = switch (outcome) {
                case ResolutionOutcome.Target t -> t.modelId();
                case ResolutionOutcome.RouteSet rs -> rs.tierOrGroup();
                default -> null;   // a refusal: no route, nothing to count
            };
            if (routeKey == null) {
                modelResolver.record(outcome);
                return new CountedResolution(outcome, current);
            }
            java.util.Set<String> needed = counting.encodingsOf(routeKey, snapshot);
            if (round > 0 && counted.containsAll(needed)) {
                modelResolver.record(outcome);
                return new CountedResolution(outcome, current);
            }
            counted.addAll(needed);
            current = intake.withCount(counting.count(counted), counted);
        }
        throw new dev.pointsman.gateway.exception.UnsupportedRequestControlException("model",
                "tokenizer mode could not settle which model this request resolves to");
    }

    // ── resolution helpers (moved verbatim) ────────────────────────────────────

    /** The route key a resolution outcome yields, or its typed refusal. {@code span} may be null
     *  (the degrade re-entry tags its own span). */
    private static String routeKeyOf(ResolutionOutcome outcome, EffectiveAllowSet allowSet,
                                     io.micrometer.tracing.Span span) {
        return switch (outcome) {
            case ResolutionOutcome.Target t -> t.modelId();
            case ResolutionOutcome.RouteSet rs -> rs.tierOrGroup();
            case ResolutionOutcome.Denied d -> {
                GatewayTracing.tag(span, "pointsman.resolution.reason", "denied");
                throw new ModelAccessDeniedException(
                        d.requested(), d.catalogModel(), List.copyOf(allowSet.modelIds()));
            }
            case ResolutionOutcome.NoCapable nc -> {
                GatewayTracing.tag(span, "pointsman.resolution.reason", "no_capable");
                throw new NoCapableModelException(
                        nc.missingCapabilities(), nc.namedModel(), List.copyOf(allowSet.modelIds()));
            }
            case ResolutionOutcome.UnservableStrict us -> {
                if (us.requested() == null || us.requested().isEmpty()) {
                    GatewayTracing.tag(span, "pointsman.resolution.reason", "model_required");
                    throw MissingModelException.required();
                }
                GatewayTracing.tag(span, "pointsman.resolution.reason", "unservable_strict");
                throw new MissingModelException(us.requested());
            }
        };
    }

    /** The refusal shape both rule-verdict exits share: the deciding counters' own numbers. */
    private static RateLimitDeniedException refusal(String verdict, LimitRuleEngine.Count ruleCount) {
        String[] refused = verdict.split(":", 2);
        boolean rpmFired = "rpm".equals(refused[0]);
        return new RateLimitDeniedException(refused[0], refused[1],
                rpmFired ? 0 : ruleCount.rpmRemaining(),
                rpmFired ? Long.MAX_VALUE : 0,
                ruleCount.retryAfterMillis());
    }

    /** REQ-S2-06: A\* = ∅, two flavors. The API body stays coarse (D-S2-5); the per-level detail
     *  goes to the admin channel (WARN + the exhaustion counter). */
    private dev.pointsman.gateway.exception.AllowSetExhaustedException allowSetExhausted(
            EffectiveAllowSet allowSet, String tenantId) {
        if (allowSet.intersectionEmpty()) {
            log.warn("[admin-alert] allowlist_intersection_empty for tenant {}: restricting levels "
                    + "{} share no model — fix the scope chain's allow-lists", tenantId,
                    allowSet.restrictingLevels());
            meters.counter("pointsman_allowset_exhausted_total", "cause", "intersection").increment();
            return dev.pointsman.gateway.exception.AllowSetExhaustedException.intersectionEmpty();
        }
        log.warn("[admin-alert] all_allowed_models_retired (zombie key) for tenant {}: {}",
                tenantId, allowSet.droppedRetired());
        meters.counter("pointsman_allowset_exhausted_total", "cause", "retired").increment();
        return dev.pointsman.gateway.exception.AllowSetExhaustedException.allRetired(allowSet.droppedRetired());
    }

    /**
     * Arc D step 4, the flip's PATH half. Flag off: the derivation, exactly as before. Flag on:
     * the path RIDES THE BUNDLE, resolved once at bundle build - zero queries here. A null
     * degrades to the derivation, counted under the one reason left standing.
     */
    private dev.pointsman.gateway.core.scope.ScopePath resolveRequestPath(
            IdentityBundle bundle, dev.pointsman.gateway.core.shadow.ScopePathShadow.Derived derived) {
        dev.pointsman.gateway.core.scope.ScopePath derivedPath = derived == null ? null : derived.path();
        if (!treeDecides || bundle == null) {
            return derivedPath;
        }
        if (bundle.resolvedPath() == null) {
            io.micrometer.core.instrument.Counter.builder("pointsman.datapath.tree.fallback")
                    .tag("reason", "no_resolved_path").register(meters).increment();
            return derivedPath;
        }
        io.micrometer.core.instrument.Counter.builder("pointsman.datapath.tree.decided")
                .tag("source", "stored").register(meters).increment();
        return bundle.resolvedPath();
    }

    /**
     * Arc D step 4, the flip's ALLOW half. Flag off: the four-level calculator. Flag on: the TREE
     * composes - the same composition the shadow compared - and the calculator's own
     * post-processing applies to the result. A projection gap falls back to the calculator,
     * counted: absent data degrades to the old answer, never to a wrong one.
     */
    private EffectiveAllowSet effectiveAllowSet(IdentityBundle chain,
            dev.pointsman.gateway.core.scope.ScopePath scopePath, RegistrySnapshot snapshot) {
        if (!treeDecides || scopePath == null) {
            return allowSetCalculator.compute(chain, snapshot);
        }
        try {
            var composition = allowSetShadow.compose(chain, scopePath);
            if (composition.hasGap()) {
                io.micrometer.core.instrument.Counter.builder("pointsman.datapath.tree.fallback")
                        .tag("reason", "policy_gap").register(meters).increment();
                return allowSetCalculator.compute(chain, snapshot);
            }
            io.micrometer.core.instrument.Counter.builder("pointsman.datapath.tree.decided")
                    .tag("source", "tree_policy").register(meters).increment();
            boolean inherits = chain.successorInheritsAllowlist() != null
                    ? chain.successorInheritsAllowlist() : allowSetCalculator.successorInheritsDefault();
            var effective = composition.effective();
            return allowSetCalculator.computeFromRaw(
                    effective.unrestricted() ? null : effective.value(),
                    effective.unrestricted() ? java.util.Set.of() : java.util.Set.of("tree"),
                    snapshot, inherits);
        } catch (RuntimeException e) {
            io.micrometer.core.instrument.Counter.builder("pointsman.datapath.tree.fallback")
                    .tag("reason", "error").register(meters).increment();
            return allowSetCalculator.compute(chain, snapshot);
        }
    }

    /**
     * S4: the request-scoped {@link BudgetGate}. {@link BudgetGate#NONE} unless there is an
     * identity AND the counter store is live. The tightest remaining balance is read once here
     * (best-effort, for the 402 body); the per-attempt reserve is the real gate (REQ-S4-02).
     *
     * <p>The estimates are the ones ADMISSION used, passed in rather than re-derived from a body.
     * They were re-derived here before the extraction, and the two agree - demonstrated on the
     * straight path and after a degrade, not assumed: the estimator reads messages, tools and
     * max_tokens, and {@code withModel} changes only the model.
     */
    /** See the constructor: blank is the default, anything unrecognised refuses the boot by name. */
    static dev.pointsman.gateway.ratelimit.BudgetFailureMode parseFailureMode(String configured) {
        if (configured == null || configured.isBlank()) {
            return dev.pointsman.gateway.ratelimit.BudgetFailureMode.DENY;
        }
        try {
            return dev.pointsman.gateway.ratelimit.BudgetFailureMode.valueOf(
                    configured.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException notAMember) {
            throw new IllegalStateException("pointsman.budget.failure-mode must be 'allow' or 'deny' "
                    + "(or absent for the default, 'deny'); got '" + configured + "'. This decides "
                    + "whether spend that cannot be verified during a counter-store outage is "
                    + "admitted, so it is refused rather than guessed.", notAMember);
        }
    }

    private BudgetGate buildBudgetGate(IdentityBundle bundle, Requirements requirements,
                                       RegistrySnapshot snapshot, String routeKey,
                                       long estPrompt, long estOutput,
                                       LimitRuleEngine.Count ruleCount, ResolutionOutcome outcome,
                                       dev.pointsman.gateway.core.scope.ScopePath scopePath,
                                       String sessionId, BigDecimal groupBound) {
        if (bundle == null) {
            return BudgetGate.NONE;                      // no identity → nothing to charge against
        }
        if (redisExecutor.getIfAvailable() == null) {
            return BudgetGate.NONE;                      // Redis off (dev / H2) → no enforcement
        }
        BudgetOracle oracle = budgetOracle.getIfAvailable();
        java.util.Optional<BigDecimal> tightest = ruleCount.budgetRemaining().isPresent()
                ? ruleCount.budgetRemaining()
                : advisoryBalance(ruleCount.costVerdict(), ruleCount.storeErrored(), budgetFailureMode,
                        ledgerFallbackReads, oracle, bundle, scopePath, meters);
        // The model-keyed recheck consults the engine for any arm whose model differs from what
        // admission already resolved: a group's EVERY arm (admission saw null), and a Target's
        // LADDER HOPS. The admission model itself is skipped: reserved once.
        String admissionModel = outcome instanceof ResolutionOutcome.Target t ? t.modelId() : null;
        // gb1: a group's arms are bound to what admission reserved on the shared caps - only when that reservation is
        // the one that gates (an ADMIT verdict over at least one enforcing cost cap). Otherwise nothing changes.
        BigDecimal bound = outcome instanceof ResolutionOutcome.RouteSet && groupBound != null
                && ruleCount.costVerdict() == dev.pointsman.gateway.ratelimit.RuleCostVerdict.ADMIT
                && ruleCount.enforcingCostCaps() > 0 ? groupBound : null;
        return new RequestBudgetGate(affordabilityFilter, meters, bundle, requirements, snapshot,
                estPrompt, estOutput, tightest, tracing, ruleCount.costVerdict(),
                ruleCount.storeErrored(), oracle, limitRuleEngine, scopePath, admissionModel, sessionId,
                budgetFailureMode, ruleCount.enforcingCostCaps(), ledgerFallbackReads, bound);
    }

    /**
     * gb1: the distinct price levels of a ROUTE SET's eligible members, dearest first, on the gate's own estimate basis
     * ({@link AffordabilityFilter#estCost}: registry rates, the image/tool multiplier, zero when unpriced) and never below
     * {@code floor} (the old estimate of the group's name, so a configured flat price still applies). Empty for anything
     * that is not a route set - a Target keeps its own price.
     */
    List<BigDecimal> groupPriceLevels(ResolutionOutcome outcome, Requirements requirements, RegistrySnapshot snapshot,
                                      long estPrompt, long estOutput, BigDecimal floor) {
        if (!(outcome instanceof ResolutionOutcome.RouteSet rs) || rs.eligible().isEmpty()) {
            return List.of();
        }
        java.util.TreeSet<BigDecimal> levels = new java.util.TreeSet<>(java.util.Comparator.reverseOrder());
        for (String model : rs.eligible()) {
            BigDecimal est = affordabilityFilter.estCost(model, requirements, snapshot, estPrompt, estOutput);
            levels.add((floor != null && floor.compareTo(est) > 0 ? floor : est).stripTrailingZeros());
        }
        return List.copyOf(levels);
    }

    /** gb1/gb2: a route set's shared reservation, and the price level that decided it (the gate's bound). */
    private record PricedCount(LimitRuleEngine.Count count, BigDecimal bound) { }

    /**
     * gb1/gb2: reserve a ROUTE SET's shared cost at its price levels, dearest first. A level refused for money (see
     * {@link #priceLevelRefused}) wrote nothing (all-or-nothing), so the next cheaper level is tried and a cheap eligible
     * member stays usable when only a dearer one would cross a cap. Non-final levels are probes; the last is the
     * ordinary reservation and verdict. ONE implementation for the request's own route set and for a degrade substitute
     * that is a route set ({@code spentRule} non-null: the hop is spent at every level).
     */
    private PricedCount reserveAtPriceLevels(List<BigDecimal> levels, IdentityBundle bundle,
                                             dev.pointsman.gateway.core.scope.ScopePath scopePath, long tokens,
                                             java.util.UUID spentRule, String sessionId, String stage) {
        LimitRuleEngine.Count count = null;
        BigDecimal bound = null;
        for (int level = 0; level < levels.size(); level++) {
            if (count != null) {
                if (!priceLevelRefused(count)) {
                    break;
                }
                count.release();
            }
            final BigDecimal levelCost = levels.get(level);
            final boolean probe = level < levels.size() - 1;
            count = tracing.in(level == 0 ? stage : "ratelimit.reserve-level", span ->
                    limitRuleEngine.attemptPriceLevel(bundle, scopePath, tokens, levelCost, spentRule, sessionId, probe));
            bound = levelCost;
        }
        return new PricedCount(count, bound);
    }

    /** gb1: a group price level refused for MONEY (a spend cap, or a cost degrade/throttle crossing), so a cheaper level
     *  may still fit. Anything else - rate limits, a fence, a store error, an unrecorded manifest - is the request's own
     *  verdict at every level, and stops the descent. gb2: decided by the counter that crossed (a cost counter), not by
     *  the verdict alone - a RATE degrade or throttle at a probe used to descend and narrow the group for no money reason. */
    static boolean priceLevelRefused(LimitRuleEngine.Count count) {
        if (!count.costCrossing()) {
            return false;
        }
        if (count.costVerdict() == dev.pointsman.gateway.ratelimit.RuleCostVerdict.REFUSE) {
            String r = count.wouldRefuse();
            return r != null && r.startsWith("budget:");
        }
        return count.costVerdict() == dev.pointsman.gateway.ratelimit.RuleCostVerdict.ADMIT
                && (count.degradePending() || count.holdPending());
    }

    static final String ADVISORY_READ_FAILURES = "pointsman.budget.advisory_read_failures";
    static final String ADVISORY_READ_SKIPPED = "pointsman.budget.advisory_read_skipped";
    /** fast-refusal v5: an advisory read that holds its request this long is logged once, at INFO, with its duration. */
    static final long ADVISORY_READ_SLOW_MILLIS = 250L;

    /**
     * The advisory balance, outage-aware (review of the 15 September stores smoke). With the counter store errored,
     * {@code deny} never reads the ledger - the read decides nothing, and each one held a pooled connection while the
     * gateway refused anyway - and {@code allow} reads it only with a permit from the gateway-wide ledger fallback bound,
     * never waiting for one. A healthy store reads as before.
     */
    static java.util.Optional<BigDecimal> advisoryBalance(
            dev.pointsman.gateway.ratelimit.RuleCostVerdict verdict, boolean storeErrored,
            dev.pointsman.gateway.ratelimit.BudgetFailureMode mode, java.util.concurrent.Semaphore ledgerFallback,
            BudgetOracle oracle, IdentityBundle bundle, dev.pointsman.gateway.core.scope.ScopePath scopePath,
            MeterRegistry meters) {
        // A REQUEST THAT IS ALREADY REFUSING READS NOTHING. FENCED and REFUSE are decided before this
        // runs and no historical sum can overturn either; the read would only decorate a body the
        // caller never receives. THE FENCED PATH IS THE ONE THAT ESCAPED the September stores review:
        // storeErrored was false (the store answered - it answered that its balance cannot be believed),
        // so this fell through to the unbounded read and put month-long spend sums back on the admission
        // path for the whole window between a counter recovering and its store checks passing.
        if (verdict == dev.pointsman.gateway.ratelimit.RuleCostVerdict.FENCED
                || verdict == dev.pointsman.gateway.ratelimit.RuleCostVerdict.REFUSE) {
            meters.counter(ADVISORY_READ_SKIPPED, "reason", "refusing").increment();
            return java.util.Optional.empty();
        }
        // fast-refusal v5 (10 Nov): UNRECORDED IS DECIDED TOO. The reservation manifest could not be written, and
        // RequestBudgetGate.reserve throws 503 accounting_unavailable for this verdict on the first model it is asked
        // for, before any dispatch and before any other check. No balance can change that, and a cache hit reads none.
        // In stage 149 this read was a SECOND wait on the pool whose exhaustion had just failed the manifest: three
        // refusals took 4.0 s instead of 2.0 s. Its own reason, so a run can count it apart from fenced and refused.
        if (verdict == dev.pointsman.gateway.ratelimit.RuleCostVerdict.UNRECORDED) {
            meters.counter(ADVISORY_READ_SKIPPED, "reason", "unrecorded").increment();
            return java.util.Optional.empty();
        }
        if (storeErrored && mode == dev.pointsman.gateway.ratelimit.BudgetFailureMode.DENY) {
            meters.counter(ADVISORY_READ_SKIPPED, "reason", "deny").increment();
            return java.util.Optional.empty();
        }
        // EVERY advisory read takes a permit, breaker state included, and never waits for one. This is
        // an optional balance for a 402 body and the affordability filter: it must never be able to
        // occupy the connection pool that identity resolution needs. The HEALTHY path was unbounded
        // before, and that is what exhausted the pool during WARMUP - before any fault was injected -
        // while capped counters were still initialising against a five-million-row ledger (fault runs,
        // 16 September: total=20, active=20, idle=0, waiting=202, and both gateways then refused every
        // request, capped and uncapped alike, at the auth filter).
        if (!ledgerFallback.tryAcquire()) {
            meters.counter(ADVISORY_READ_SKIPPED, "reason", "bounded").increment();
            return java.util.Optional.empty();
        }
        long advisoryStartedNanos = System.nanoTime();
        try {
            return advisoryTightestRemaining(oracle, bundle, scopePath, meters);
        } finally {
            ledgerFallback.release();
            // fast-refusal v5: one line per SLOW read, under the request id in the MDC. Stage 149 left three
            // delayed refusals without a per-request trace; a failed read was logged at debug only.
            long advisoryMillis = (System.nanoTime() - advisoryStartedNanos) / 1_000_000L;
            if (advisoryMillis >= ADVISORY_READ_SLOW_MILLIS) {
                log.info("Advisory budget read held this request for {} ms (verdict {}, counter store errored {}). "
                        + "It decides nothing; the per-attempt reserve is the gate.", advisoryMillis, verdict, storeErrored);
            }
        }
    }

    /**
     * The ADVISORY balance for a request that reserved no cost counter - best-effort, for the 402 body
     * and affordability filtering; the per-attempt reserve is the gate. It is a database read on EVERY
     * such request, uncapped traffic included, so an unavailable database used to escape from here as
     * {@code 502 provider_error} although no budget applied (dependency-outage drill, 2026-09-14).
     *
     * <p>An unavailable database now means "no advisory balance", counted. The budget DECISION is
     * unchanged: a healthy counter store never consults the oracle (pinned by
     * {@code BudgetOutageModeTest.aHealthyStoreNeverConsultsTheOracle}), and an errored store reaches
     * {@code RequestBudgetGate.failClosedAdmit}, which proves or refuses on its own. Anything that is
     * not unavailability is a defect and still propagates.
     */
    static java.util.Optional<BigDecimal> advisoryTightestRemaining(BudgetOracle oracle, IdentityBundle bundle,
            dev.pointsman.gateway.core.scope.ScopePath scopePath, MeterRegistry meters) {
        if (oracle == null) {
            return java.util.Optional.empty();
        }
        try {
            return oracle.tightestRemaining(bundle, scopePath);
        } catch (RuntimeException e) {
            if (!dev.pointsman.gateway.exception.DatabaseUnavailability.isUnavailable(e)) {
                throw e;
            }
            meters.counter(ADVISORY_READ_FAILURES).increment();
            log.debug("Advisory budget read skipped, database unavailable: {}", e.toString());
            return java.util.Optional.empty();
        }
    }

    // ── pricing (moved from the controller: one chokepoint for counter, ledger and trace) ──────

    /** Per-model cost from the SERVED model and its usage split, cache-aware when reported. */
    public BigDecimal costOf(String servedModel, Usage usage) {
        return costOf(modelRegistry.snapshot(), servedModel, usage);
    }

    public BigDecimal costOf(RegistrySnapshot pinned, String servedModel, Usage usage) {
        RegistrySnapshot prices = pinned == null ? modelRegistry.snapshot() : pinned;
        if (usage == null) {
            return BigDecimal.ZERO;
        }
        // THE DELIBERATE DIVERGENCE, and it will look like a bug to whoever finds it: for a
        // request that WROTE a cache entry, this ledgers the real, higher cost, while
        // RewardComputer omits the cost component entirely. Both are right. The ledger records
        // what was spent; the reward declines to teach the learner from a number whose payoff
        // lands on later turns it cannot see.
        if (servedModel != null && usage.uncachedPromptTokens() != null
                && prices.isPriced(servedModel)) {
            var entry = prices.entry(servedModel);
            cachePricingObserver.observe(servedModel, usage, entry);

        }
        return dev.pointsman.gateway.tenancy.UsageCosts.cost(prices, servedModel, usage, pricePer1kTokens);
    }

    /** Cost in USD: the model's rates from the snapshot when priced; otherwise the flat fallback
     *  over the total. A {@code 0} flat price yields {@code ZERO} for unlisted models. */
    public BigDecimal costOf(String model, long promptTokens, long completionTokens) {
        if (model != null && modelRegistry.snapshot().isPriced(model)) {
            return modelRegistry.snapshot().cost(model, (int) promptTokens, (int) completionTokens);
        }
        long totalTokens = promptTokens + completionTokens;
        if (pricePer1kTokens.signum() == 0 || totalTokens <= 0) {
            return BigDecimal.ZERO;
        }
        return pricePer1kTokens.multiply(BigDecimal.valueOf(totalTokens))
                .divide(BigDecimal.valueOf(1000), 6, java.math.RoundingMode.HALF_UP);
    }

    // ── span helpers (moved) ───────────────────────────────────────────────────

    /** Compact requires(r) summary for the resolve span (closed vocabulary — never content). */
    private static String requiresSummary(Requirements r) {
        java.util.List<String> parts = new java.util.ArrayList<>();
        r.inputModalities().forEach(m -> parts.add(m.name().toLowerCase(Locale.ROOT)));
        if (r.tools()) {
            parts.add("tools");
        }
        if (r.structuredOutput()) {
            parts.add("structured_output");
        }
        if (r.streaming()) {
            parts.add("streaming");
        }
        return parts.isEmpty() ? "none" : String.join(",", parts);
    }

    /** |E(r)| as the resolve span sees it: a Target is a set of one; error shapes are empty. */
    private static int eligibleSize(ResolutionOutcome outcome) {
        return switch (outcome) {
            case ResolutionOutcome.Target t -> 1;
            case ResolutionOutcome.RouteSet rs -> rs.eligible().size();
            default -> 0;
        };
    }

    /** A unique id for this request, used as the concurrency-gauge member (admit ↔ release). */
    private static String requestId() {
        return java.util.UUID.randomUUID().toString();
    }

    /**
     * ONE admitted request: what admission decided, what it is holding, and the two ways it ends.
     *
     * <p>The disclosure fields are FACTS, not headers. The caller renders them - and for a degrade
     * it MUST: a silent substitution is a lie about what served, so {@link #degraded()} carries an
     * obligation the caller cannot skip. That obligation used to be unskippable because the
     * emission sat inline; moving it out makes it forgettable for the first time, and a second
     * caller arrives soon. It is stated here so the next endpoint inherits it rather than
     * rediscovering it, and {@code RulesDecideTest}'s degrade pins hold the chat caller to it.
     */
    public final class Admission {

        private final IdentityBundle bundle;
        private final RegistrySnapshot snapshot;
        private final EffectiveAllowSet allowSet;
        private final Requirements requirements;
        private final ResolutionOutcome resolvedOutcome;
        private final ResolutionOutcome outcome;
        private final String routeKey;
        private final dev.pointsman.gateway.core.scope.ScopePath scopePath;
        private final LimitRuleEngine.Count ruleCount;
        private final ConcurrencySlot slot;
        private final BudgetGate budgetGate;
        private final String degradedFrom;
        private final String degradedTo;
        private final boolean degradeExhausted;

        Admission(IdentityBundle bundle, RegistrySnapshot snapshot, EffectiveAllowSet allowSet,
                  Requirements requirements, ResolutionOutcome resolvedOutcome,
                  ResolutionOutcome outcome, String routeKey,
                  dev.pointsman.gateway.core.scope.ScopePath scopePath,
                  LimitRuleEngine.Count ruleCount, ConcurrencySlot slot, BudgetGate budgetGate,
                  String degradedFrom, String degradedTo, boolean degradeExhausted) {
            this.bundle = bundle;
            this.snapshot = snapshot;
            this.allowSet = allowSet;
            this.requirements = requirements;
            this.resolvedOutcome = resolvedOutcome;
            this.outcome = outcome;
            this.routeKey = routeKey;
            this.scopePath = scopePath;
            this.ruleCount = ruleCount;
            this.slot = slot;
            this.budgetGate = budgetGate;
            this.degradedFrom = degradedFrom;
            this.degradedTo = degradedTo;
            this.degradeExhausted = degradeExhausted;
        }

        public RegistrySnapshot snapshot() { return snapshot; }
        public EffectiveAllowSet allowSet() { return allowSet; }
        public Requirements requirements() { return requirements; }
        /** What RESOLUTION decided, before any degrade - the first disclosure's subject. */
        public ResolutionOutcome resolvedOutcome() { return resolvedOutcome; }

        /** What SERVES: the substitute when a degrade fired, the resolved outcome otherwise. */
        public ResolutionOutcome outcome() { return outcome; }
        public String routeKey() { return routeKey; }
        public dev.pointsman.gateway.core.scope.ScopePath scopePath() { return scopePath; }
        public LimitRuleEngine.Count ruleCount() { return ruleCount; }
        public ConcurrencySlot slot() { return slot; }
        public BudgetGate budgetGate() { return budgetGate; }

        /** The reserve-time figures the caller discloses. MAX (no rule spoke) is the caller's to
         *  suppress, exactly as before: these are the counters' own numbers, unrendered. */
        public long rpmRemaining() { return ruleCount.rpmRemaining(); }

        public long tpmRemaining() { return ruleCount.tpmRemaining(); }

        /** Whether a DEGRADE rule substituted the model. When true the caller MUST disclose it. */
        public boolean degraded() { return degradedFrom != null; }

        public String degradedFrom() { return degradedFrom; }

        public String degradedTo() { return degradedTo; }

        /** A second degrade crossed on the re-entry and the hop is spent - part of the disclosure. */
        public boolean degradeExhausted() { return degradeExhausted; }

        /**
         * The ONE settlement (September 2026 review, slice 2): reconcile the rule counters to the
         * value's truth, release the slot, write the durable usage row from the same value, and tag
         * the span. The value was built where the money was known - at the provider call, before
         * any output transformation - so the counter, the ledger, the metrics and the trace agree
         * by construction, and nothing here reads a response header or a capture's presence to
         * decide what was spent.
         *
         * <p>A cache hit and a coalesced follower reconcile to ZERO tokens and cost: no provider
         * consumed anything on their behalf, so the reserve comes back; their rows still record
         * the delivery, labelled by {@code origin}. {@code latencyMs} is the caller's: the receipt
         * stamp is a servlet attribute, and this class knows nothing about HTTP.
         */
        /** Settlement happens ONCE per admission, whichever of {@link #settle} and
         *  {@link #settleBilled} gets there first: the counters and the slot are once-guarded on
         *  their own, and this guards the ledger row and the metric the same way. */
        private final java.util.concurrent.atomic.AtomicBoolean settled =
                new java.util.concurrent.atomic.AtomicBoolean(false);

        /** V52: the client request identity every row this admission writes carries. Set by the HTTP
         *  caller, because this class knows nothing about HTTP; NONE until then. */
        private volatile dev.pointsman.gateway.tenancy.RequestIdentity requestIdentity =
                dev.pointsman.gateway.tenancy.RequestIdentity.NONE;

        public void requestIdentity(dev.pointsman.gateway.tenancy.RequestIdentity identity) {
            this.requestIdentity = identity == null ? dev.pointsman.gateway.tenancy.RequestIdentity.NONE : identity;
        }

        /** Whether this admission has already been settled (by either settlement). */
        public boolean isSettled() {
            return settled.get();
        }

        public void settle(ExecutionResult result, RoutingOutcome servedOutcome, Long latencyMs) {
            if (settled.get()) {
                return;
            }
            secureLedgerIdentity(result);   // R8: may refuse - and then NOTHING is settled, so abandon() releases
            if (!settled.compareAndSet(false, true)) {
                return;
            }
            long tokens = result.upstream() ? result.totalTokens() : 0L;
            BigDecimal cost = result.upstream() ? result.cost() : BigDecimal.ZERO;
            tagServing(tracing.currentSpan(), result.upstream() ? servedOutcome : null, cost);
            ruleCount.reconcile(tokens, cost);
            if (slot != null) {
                slot.release();
            }
            recordUsage(result, 200, null, tracing.currentTraceId(), latencyMs);
            recordGoldenSpend(result, servedOutcome);
        }

        /**
         * The settlement for a request whose provider call COMPLETED AND BILLED and which then
         * left by throwing - an enforcing output-stage guardrail is the designed case (ruling R2).
         * The client's outcome is the refusal; the provider's is the bill. Tokens and cost
         * reconcile to what was billed, the slot comes back, the row carries the client's status
         * and error type with the provider's counts and cost, and the request count stays burned.
         * Idempotent with the caller's later {@link #abandon()} by the same once-flags.
         */
        public void settleBilled(ExecutionResult result, RoutingOutcome servedOutcome,
                                 int status, String errorType, Long latencyMs) {
            if (settled.get()) {
                return;
            }
            secureLedgerIdentity(result);   // R8: may refuse - and then NOTHING is settled, so abandon() releases
            if (!settled.compareAndSet(false, true)) {
                return;
            }
            BigDecimal cost = result.upstream() ? result.cost() : BigDecimal.ZERO;
            tagServing(tracing.currentSpan(), result.upstream() ? servedOutcome : null, cost);
            ruleCount.reconcile(result.upstream() ? result.totalTokens() : 0L, cost);
            if (slot != null) {
                slot.release();
            }
            recordUsage(result, status, errorType, tracing.currentTraceId(), latencyMs);
            recordGoldenSpend(result, servedOutcome);
        }

        /**
         * The exit for a request that leaves admission by THROWING before anything reached a
         * provider (review finding 8.3): refund what was only ever an estimate, keep what was
         * deliberately spent. A request whose provider call completed and billed and which THEN
         * threw is not this case: it goes through {@link #settleBilled} first (ruling R2), and this
         * method's once-guarded reconcile then finds nothing left to do.
         *
         * <p>{@code reconcile(0, ZERO)} moves the TOKENS and COST counters to the truth for the
         * case this covers - nothing reached a provider - and touches the REQUESTS counters not at
         * all, by construction.
         * That asymmetry is a ruling: a caller who is refused, blocked or errored has still made a
         * request; what they have not done is consume tokens or money. Anyone tempted to refund
         * the request count here is undoing the retry-storm defense (five-axis-plan N-3).
         *
         * <p><b>Idempotent, by the same mechanism it always had:</b> {@code Count.reconcile} guards
         * with an {@code AtomicBoolean} once-flag ({@code done.compareAndSet}), and
         * {@code ConcurrencySlot.release} with its own {@code released} flag. So an exit that
         * already settled before something later threw is not double-counted, and the seam's own
         * refund and the caller's cannot collide. Never throws.
         */
        public void abandon() {
            refund(slot, ruleCount);
        }

        /** The single refund implementation, reachable before an Admission exists. */
        static void refund(ConcurrencySlot slot, LimitRuleEngine.Count ruleCount) {
            ruleCount.release();   // tokens and cost to the truth; the burn stands; the manifest rows RELEASED, not settled
            if (slot != null) {
                slot.release();
            }
        }

        /**
         * Bounded-journal round (R8): a settlement that made no provider send (a cache hit, a coalesced delivery) has no
         * journal record yet, so its row would be the request's FIRST - a new identity the journal may refuse at
         * admission. Secure it (the request intent) while nothing is settled: a refusal throws here, the admission is
         * still unsettled, and the caller's {@link #abandon()} releases the reservation (manifest rows RELEASED) instead
         * of a reconcile whose record never lands. An upstream result already holds its intent (written at its first
         * dispatch). Also called by the controller before it announces a cache hit, so a refused hit carries no
         * {@code X-Cache} header. No-op where no row would be written.
         */
        public void secureLedgerIdentity(ExecutionResult result) {
            if (bundle == null || result == null || result.upstream() || result.servedModel() == null) {
                return;
            }
            usageRecorder.secureRequestIdentity(bundle, requestIdentity, result.servedModel(), result.servedProvider());
        }

        /** Persists the durable {@code usage_events} row (async, fail-safe) from the settlement
         *  value. No-op on a null bundle (the legacy path) or a value with no served model. */
        private void recordUsage(ExecutionResult result, int status, String errorType,
                                 String traceId, Long latencyMs) {
            if (bundle == null || result.servedModel() == null) {
                return;
            }
            // Priced as a stage, with a caveat worth knowing before reading the number:
            // record is @Async, so what this measures is the HANDOFF to the executor on the
            // request thread - which is exactly the part that sits in the dispatch bucket - and not
            // the database write, which happens off-thread and is not on any request's critical
            // path. A near-zero here is the correct answer, and a non-zero one means the executor's
            // queue is backing up, which is worth its own alarm.
            tracing.in("ledger.write", span -> {
                usageRecorder.record(bundle, requestIdentity, result, status, errorType, traceId, latencyMs,
                        ruleCount.settlementReservation());   // slice S3: the record settles the ADMITTED rows
                return null;
            });
        }

        /**
         * O-5 golden $ signals — emitted on the REQUEST thread (the server span is current, so
         * these counters carry an exemplar linking the spike to a trace). Bounded labels ONLY:
         * {@code model} + {@code provider} — never tenant/key/user.
         *
         * <p>A served request records its spend; a cache hit records the AVOIDED provider spend -
         * the "does the cache pay for itself?" number. A coalesced follower records neither: its
         * leader's row and counter carry the call. Both guard {@code > 0} so unpriced models
         * create no zero series.
         */
        private void recordGoldenSpend(ExecutionResult result, RoutingOutcome servingOutcome) {
            if (result.servedModel() == null) {
                return;
            }
            if (result.origin() == ExecutionResult.Origin.CACHE) {
                BigDecimal saved = costOf(result.servedModel(), result.usage());   // the provider call the hit avoided
                if (saved.signum() > 0) {
                    meters.counter("gateway.cache.cost_saved.usd", "model", result.servedModel())
                            .increment(saved.doubleValue());
                }
                return;
            }
            if (result.upstream() && result.cost().signum() > 0) {
                meters.counter("gateway.request.cost.usd", "model", result.servedModel(),
                                "provider", providerLabel(servingOutcome))
                        .increment(result.cost().doubleValue());
            }
        }
    }

    /** The serving provider from the arm id ({@code provider:model}); {@code unknown} when absent. */
    private static String providerLabel(RoutingOutcome outcome) {
        if (outcome == null || outcome.armId() == null) {
            return "unknown";
        }
        int cut = outcome.armId().indexOf(':');
        return cut > 0 ? outcome.armId().substring(0, cut) : outcome.armId();
    }

    /** Server-span enrichment at the reconcile point: the provider that ACTUALLY answered and the
     *  request's cost — the SAME BigDecimal the counter and ledger use, so all three agree. */
    private static void tagServing(io.micrometer.tracing.Span serverSpan,
                                   RoutingOutcome outcome, BigDecimal cost) {
        if (outcome != null && outcome.armId() != null) {
            int cut = outcome.armId().indexOf(':');
            GatewayTracing.tag(serverSpan, "pointsman.provider.selected",
                    cut > 0 ? outcome.armId().substring(0, cut) : outcome.armId());
        }
        GatewayTracing.tag(serverSpan, "pointsman.cost.usd",
                cost == null ? "0" : cost.toPlainString());
    }
}
