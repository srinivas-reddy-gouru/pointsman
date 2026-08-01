package io.illg.gateway.core.shadow;

import io.illg.gateway.core.scope.ScopePath;
import io.illg.gateway.core.scope.ScopeRef;
import io.illg.gateway.core.store.Derivation;
import io.micrometer.core.instrument.MeterRegistry;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The data-plane shadow: derive a credential's {@link ScopePath} beside the guardrail scope string
 * the request already computed, compare the two, and COUNT. Since the controller began passing
 * the path to guardrail resolution, {@link #observe} is also THE derivation resolution uses - it
 * returns what it counted, so there is exactly one derivation per request and the path the
 * comparison measures is the path the rules walk.
 *
 * <p><b>DERIVED, NOT LOADED.</b> The path is computable with ZERO QUERIES from the identifiers
 * already in hand, using the same {@link Derivation} the V26 backfill used - root, then the
 * organisation's tenant scope, then the application's group scope when there is one. Loading it
 * would put a database read on the request path for a value nothing reads.
 * {@code CoreStore.loadCredentialPath} remains the stored answer, and
 * {@code ScopePathShadowTest} pins that the two agree - that is what keeps derivation and storage
 * honest.
 *
 * <p><b>Three outcomes, because absent data must be distinguishable from a real disagreement.</b>
 * {@code no_path} is the DELIVERABLE: it answers how many requests resolve without a tenant, on
 * real traffic rather than as a row count, and it is the input to the step that follows.
 *
 * <p><b>THE NAMING HAZARD, and why {@link ScopePath#tenantId()} is not used here.</b> That method
 * returns the tenant's SCOPE identifier - correct in its own world, and wrong for a comparison
 * against a string built from the ORGANISATION identifier. A comparison built on it would report a
 * disagreement for every organisation-backed credential while looking entirely reasonable at the
 * call site. The tenant SOURCE comes from the map instead.
 */
public final class ScopePathShadow {

    static final String COUNTER = "illg.shadow.scope_path";

    private ScopePathShadow() {
    }

    /** What the derivation produced: the path, and each scope's SOURCE identifier. */
    public record Derived(ScopePath path, Map<UUID, UUID> sources, UUID tenantSource) { }

    /**
     * Build the path a credential resolves to, from its identifiers alone.
     *
     * <p>{@code userId} is deliberately absent: a principal is not in the tree, so a key
     * attributed to a user still resolves to its application or organisation scope.
     */
    public static Derived derive(UUID appId, UUID orgId) {
        List<ScopeRef> targetFirst = new ArrayList<>(3);
        Map<UUID, UUID> sources = new LinkedHashMap<>(2);
        if (appId != null) {
            UUID appScope = Derivation.appScopeId(appId);
            targetFirst.add(new ScopeRef(appScope, ScopeRef.Kind.GROUP));
            sources.put(appScope, appId);
        }
        UUID tenantSource = null;
        if (orgId != null) {
            UUID orgScope = Derivation.orgScopeId(orgId);
            targetFirst.add(new ScopeRef(orgScope, ScopeRef.Kind.TENANT));
            sources.put(orgScope, orgId);
            tenantSource = orgId;
        }
        targetFirst.add(new ScopeRef(Derivation.rootScopeId(), ScopeRef.Kind.PLATFORM));
        return new Derived(new ScopePath(targetFirst), Map.copyOf(sources), tenantSource);
    }

    /**
     * Compare and count, and RETURN the derivation - the single derivation per request, shared by
     * the counter and by guardrail resolution (the caller passes {@code result.path()} on). The
     * {@code existingScope} is the string the request already uses for guardrail tenancy; it is an
     * organisation identifier when there is one, and otherwise a key identifier or an anonymous
     * salt, neither of which ever matched an override row.
     *
     * <p>Never throws: a shadow that can break the request it observes is not a shadow. On a
     * derivation failure it counts {@code error} and returns null, and a null return means the
     * caller resolves by string - the way the request always has.
     */
    public static Derived observe(MeterRegistry meters, UUID appId, UUID orgId, String existingScope) {
        try {
            Derived derived = derive(appId, orgId);
            UUID tenantSource = derived.tenantSource();
            String outcome;
            if (tenantSource == null) {
                outcome = "no_path";
            } else if (tenantSource.toString().equals(existingScope)) {
                outcome = "agree";
            } else {
                outcome = "disagree";
            }
            meters.counter(COUNTER, "outcome", outcome).increment();
            return derived;
        } catch (RuntimeException e) {
            meters.counter(COUNTER, "outcome", "error").increment();
            return null;
        }
    }
}
