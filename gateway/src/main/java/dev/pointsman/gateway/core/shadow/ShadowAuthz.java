package dev.pointsman.gateway.core.shadow;

import dev.pointsman.gateway.core.authz.Authz;
import dev.pointsman.gateway.core.grant.Grant;
import dev.pointsman.gateway.core.grant.Role;
import dev.pointsman.gateway.core.principal.PrincipalRef;
import dev.pointsman.gateway.core.scope.ScopePath;
import dev.pointsman.gateway.core.store.CoreStore;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The shadow authorization comparator (CORE-2b) and, since CORE-3b, the DECISION SEAM the old
 * gates route through. Two modes, chosen by {@code pointsman.authz.core.decides} (CORE-5: DEFAULT
 * TRUE - the new model decides, and observation is a permanent property of the build rather
 * than a window someone sits through; the old model remains only as the fallback):
 *
 * <ul>
 *   <li><b>Flag off (explicit opt-out):</b> the OLD check decides, exactly as before the flip; the new
 *       model only computes and compares ({@link #compare}). Byte-identical to CORE-2b.</li>
 *   <li><b>Flag on (THE DEFAULT since CORE-5):</b> the NEW model decides wherever it can compare; the old answer becomes
 *       the reversed shadow, counted on the same comparison counters, disagreements WARNed
 *       with the decider named. A NOT_COMPARABLE evaluation (unprojected principal or scope)
 *       or ANY internal failure FALLS BACK to the old decision - counted per gate and reason
 *       on {@code pointsman.authz.core.fallback}, never silent, and summarised at shutdown.</li>
 * </ul>
 *
 * <p>The required-role mapping the call sites use is itself a HYPOTHESIS, recorded here:
 * requireVisible compares against VIEWER, requireUse against DEVELOPER, requireManage against
 * ADMIN, and the old global-admin fast path needs no special case because the projection put
 * OWNER at the root, which is on every path. A disagreement indicts one of these mappings or
 * one of V25's, and is characterised rather than fixed.
 *
 * <p>Old-world identifiers are bridged by recomputing V25's derivation through the ONE shared
 * Java source ({@link dev.pointsman.gateway.core.store.Derivation}): principals reuse the account
 * id, org scopes derive from 'scope:org:&lt;id&gt;', workspace scopes from 'scope:app:&lt;id&gt;'.
 *
 * <p>THE ABSOLUTE PROPERTY SURVIVES THE FLIP: no failure in here may ever break a request.
 * {@link #compare} swallows everything (and call sites wrap again - the double wall);
 * {@link #decide} converts every internal failure into a counted fallback to the old answer.
 * {@code pointsman.shadow.authz.enabled} (default true) silences only the flag-off comparison
 * path; it does not affect the decision path, which the decides flag alone governs.
 */
@Component
public class ShadowAuthz {

    private static final Logger log = LoggerFactory.getLogger(ShadowAuthz.class);

    public enum Outcome { AGREE, DISAGREE, NOT_COMPARABLE, ERROR }

    /** Which old-world table the target id lives in - decides the scope-id derivation.
     *  ROOT (CORE-4) is the operator-only case: the target is the platform root itself and
     *  the source id is ignored - also the ruled degradation for a null owning org. */
    public enum TargetKind { ROOT, ORG, WORKSPACE }

    /** One evaluation of the new model: can it compare, what does it answer, and - when it
     *  cannot - WHY, as a coarse bounded reason ({@code missing_principal|missing_scope}). */
    record Evaluation(boolean comparable, boolean allowed, String reason) {
        static final Evaluation MISSING_PRINCIPAL = new Evaluation(false, false, "missing_principal");
        static final Evaluation MISSING_SCOPE = new Evaluation(false, false, "missing_scope");

        static Evaluation of(boolean allowed) {
            return new Evaluation(true, allowed, null);
        }
    }

    private final CoreStore store;
    private final MeterRegistry meters;
    private final boolean enabled;
    private final boolean coreDecides;
    private final Counter agree;
    private final Counter disagree;
    private final Counter notComparable;
    private final Counter error;
    private final AtomicLong agreeCount = new AtomicLong();
    private final AtomicLong disagreeCount = new AtomicLong();
    private final AtomicLong notComparableCount = new AtomicLong();
    private final AtomicLong errorCount = new AtomicLong();
    private final Map<String, AtomicLong> fallbackTally = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> notComparableTally = new ConcurrentHashMap<>();

    public ShadowAuthz(CoreStore store, MeterRegistry meters,
                       @Value("${pointsman.shadow.authz.enabled:true}") boolean enabled,
                       @Value("${pointsman.authz.core.decides:true}") boolean coreDecides) {
        this.store = store;
        this.meters = meters;
        this.enabled = enabled;
        this.coreDecides = coreDecides;
        this.agree = meters.counter("pointsman.shadow.authz.comparisons", "outcome", "agree");
        this.disagree = meters.counter("pointsman.shadow.authz.comparisons", "outcome", "disagree");
        this.notComparable = meters.counter("pointsman.shadow.authz.comparisons", "outcome", "not_comparable");
        this.error = meters.counter("pointsman.shadow.authz.comparisons", "outcome", "error");
    }

    /**
     * CORE-3b: the one decision seam the gates call. Returns the answer the request must obey.
     * Flag off: the old decision stands and the new model only compares. Flag on: the new
     * model decides when comparable; otherwise the OLD decision is served as a counted
     * fallback. NEVER throws - an internal failure while deciding is itself a counted
     * fallback, so a broken bridge degrades to exactly the pre-flip behaviour.
     */
    public boolean decide(String gate, UUID accountId, TargetKind targetKind, UUID targetId,
                          Role required, boolean oldAllowed) {
        if (!coreDecides) {
            compare(gate, accountId, targetKind, targetId, required, oldAllowed);
            return oldAllowed;
        }
        try {
            Evaluation eval = evaluate(accountId, targetKind, targetId, required);
            if (!eval.comparable()) {
                recordNotComparable(gate, eval.reason());
                fallback(gate, "not_comparable");
                return oldAllowed;
            }
            if (eval.allowed() == oldAllowed) {
                agree.increment();
                agreeCount.incrementAndGet();
            } else {
                disagree.increment();
                disagreeCount.incrementAndGet();
                log.warn("authz flip DISAGREE (core decides) gate={} principal={} scope={} required={} old={} new={}",
                        gate, accountId, deriveScopeId(targetKind, targetId), required, oldAllowed, eval.allowed());
            }
            return eval.allowed();
        } catch (Throwable t) {
            error.increment();
            errorCount.incrementAndGet();
            fallback(gate, "error");
            return oldAllowed;
        }
    }

    /**
     * Compare the old model's already-made decision with the new model's answer. NEVER throws:
     * every failure inside is swallowed and counted as ERROR. Returns the outcome for tests;
     * production call sites ignore the return value.
     */
    public Outcome compare(String gate, UUID accountId, TargetKind targetKind, UUID targetId,
                           Role required, boolean oldAllowed) {
        if (!enabled) {
            return Outcome.NOT_COMPARABLE;
        }
        try {
            Evaluation eval = evaluate(accountId, targetKind, targetId, required);
            if (!eval.comparable()) {
                recordNotComparable(gate, eval.reason());
                return Outcome.NOT_COMPARABLE;
            }
            if (eval.allowed() == oldAllowed) {
                agree.increment();
                agreeCount.incrementAndGet();
                return Outcome.AGREE;
            }
            disagree.increment();
            disagreeCount.incrementAndGet();
            log.warn("shadow authz DISAGREE gate={} principal={} scope={} required={} old={} new={}",
                    gate, accountId, deriveScopeId(targetKind, targetId), required, oldAllowed, eval.allowed());
            return Outcome.DISAGREE;
        } catch (Throwable t) {
            // the absolute property: the shadow can never affect a request
            error.increment();
            errorCount.incrementAndGet();
            return Outcome.ERROR;
        }
    }

    /**
     * The new model's answer for one gate question. Throws freely on internal failure - BOTH
     * callers wrap it ({@link #compare} counts ERROR, {@link #decide} counts a fallback).
     * Protected as the designed test seam: the flip's error-fallback pin overrides this to
     * throw, exactly as CORE-2b's licence pin overrode {@link #compare}.
     */
    protected Evaluation evaluate(UUID accountId, TargetKind targetKind, UUID targetId, Role required) {
        Optional<PrincipalRef> principal = store.findPrincipal(accountId);
        if (principal.isEmpty()) {
            return Evaluation.MISSING_PRINCIPAL;
        }
        UUID scopeId = deriveScopeId(targetKind, targetId);
        Optional<ScopePath> path = store.loadPath(scopeId);
        if (path.isEmpty()) {
            return Evaluation.MISSING_SCOPE;
        }
        Instant at = now();
        List<Grant> grants = store.aliveGrantsFor(accountId, at);
        return Evaluation.of(Authz.allow(principal.get(), grants, path.get(), required, at));
    }

    /** V25's derivation, recomputed - delegated to the ONE shared Java source (CORE-3a). */
    static UUID deriveScopeId(TargetKind kind, UUID sourceId) {
        return switch (kind) {
            case ROOT -> dev.pointsman.gateway.core.store.Derivation.rootScopeId();
            case ORG -> dev.pointsman.gateway.core.store.Derivation.orgScopeId(sourceId);
            case WORKSPACE -> dev.pointsman.gateway.core.store.Derivation.appScopeId(sourceId);
        };
    }

    /**
     * The not-comparable BREAKDOWN (CORE-4 closing). The aggregate series
     * {@code pointsman.shadow.authz.comparisons{outcome=not_comparable}} is untouched - extra tags
     * would make a DIFFERENT meter, leaving the aggregate at zero and double-counting any
     * Prometheus sum over outcome. So the breakdown gets its own name carrying gate+reason,
     * exactly as CORE-3b's fallback counter does, and its sum equals the aggregate BY
     * CONSTRUCTION because both are incremented here, from one decision.
     *
     * <p>This is CORE-5's instrument, not a debugging convenience: when the flag goes on
     * against traffic nobody wrote a fixture for, a not-comparable count with no breakdown is
     * uninvestigable - a temporary log patch cannot be applied to production and read back.
     */
    private void recordNotComparable(String gate, String reason) {
        notComparable.increment();
        notComparableCount.incrementAndGet();
        String why = reason == null ? "unknown" : reason;
        meters.counter("pointsman.shadow.authz.not_comparable", "gate", gate, "reason", why).increment();
        notComparableTally.computeIfAbsent(gate + "/" + why, k -> new AtomicLong()).incrementAndGet();
    }

    /** Counted, never silent: a metric per (gate, reason) plus the shutdown tally line. */
    private void fallback(String gate, String reason) {
        meters.counter("pointsman.authz.core.fallback", "gate", gate, "reason", reason).increment();
        fallbackTally.computeIfAbsent(gate + "/" + reason, k -> new AtomicLong()).incrementAndGet();
    }

    /** Overridable seam for tests; production reads the wall clock once per comparison. */
    protected Instant now() {
        return Instant.now();
    }

    /** The estate's own run, readable as an experiment: one summary line at context close. */
    @PreDestroy
    void logTallies() {
        log.info("shadow authz tallies: agree={} disagree={} not_comparable={} error={} "
                        + "not_comparable_by={} fallbacks={}",
                agreeCount.get(), disagreeCount.get(), notComparableCount.get(), errorCount.get(),
                notComparableTally.isEmpty() ? "none" : notComparableTally,
                fallbackTally.isEmpty() ? "none" : fallbackTally);
    }
}
