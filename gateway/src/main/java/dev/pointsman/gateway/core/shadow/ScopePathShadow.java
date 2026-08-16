package dev.pointsman.gateway.core.shadow;

import dev.pointsman.gateway.core.scope.ScopePath;
import dev.pointsman.gateway.core.scope.ScopeRef;
import dev.pointsman.gateway.core.store.Derivation;
import io.micrometer.core.instrument.MeterRegistry;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The request's ONE scope-path derivation point. {@link #observe} derives a credential's
 * {@link ScopePath} from the identifiers in hand, counts tenant-less resolutions, and returns the
 * derivation for guardrail resolution to walk - one derivation per request, shared by the counter
 * and the rules.
 *
 * <p><b>The shadow comparison is RETIRED.</b> This class began as a shadow: derive the path
 * beside the guardrail scope string, compare, and count agree/disagree while the string still
 * decided everything. Once the controller passed the path to resolution, both sides of that
 * comparison derived from the same bundle in the same request, so it no longer measured an
 * independent hypothesis - only that a derivation agrees with itself. The {@code agree} and
 * {@code disagree} outcomes are gone; the class name is kept so the metric and its history stay
 * legible.
 *
 * <p><b>What remains is the deliverable:</b> {@code no_path} answers how many requests resolve
 * WITHOUT a tenant, on real traffic rather than as a row count - the number that steered the
 * scope-path arc - and {@code error} keeps a failed derivation observable, because a null return
 * silently falls back to string resolution and silence there would hide it.
 *
 * <p><b>DERIVED, NOT LOADED.</b> The path is computable with ZERO QUERIES from the identifiers
 * already in hand, using the same {@link Derivation} the V26 backfill used - root, then the
 * organisation's tenant scope, then the application's group scope when there is one.
 * {@code CoreStore.loadCredentialPath} remains the stored answer, and
 * {@code ScopePathShadowTest} pins that the two agree - that is what keeps derivation and storage
 * honest.
 */
public final class ScopePathShadow {

    static final String COUNTER = "pointsman.shadow.scope_path";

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
     * Derive, count, and RETURN - the single derivation per request, shared by the counter and by
     * guardrail resolution (the caller passes {@code result.path()} on). A tenant-less credential
     * counts {@code no_path}; a tenant-backed one counts nothing (the agree/disagree comparison is
     * retired - see the class doc).
     *
     * <p>Never throws: a derivation that can break the request it serves defeats its purpose. On a
     * failure it counts {@code error} and returns null, and a null return means the caller
     * resolves by string - the way the request always has.
     */
    public static Derived observe(MeterRegistry meters, UUID appId, UUID orgId) {
        try {
            Derived derived = derive(appId, orgId);
            if (derived.tenantSource() == null) {
                meters.counter(COUNTER, "outcome", "no_path").increment();
            }
            return derived;
        } catch (RuntimeException e) {
            meters.counter(COUNTER, "outcome", "error").increment();
            return null;
        }
    }
}
