package dev.pointsman.gateway.guardrail.settings;

import dev.pointsman.gateway.guardrail.Guardrail;
import dev.pointsman.gateway.guardrail.GuardrailMode;
import dev.pointsman.gateway.guardrail.settings.GuardrailTenantSettings.Override;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * P5c — THE clamp. The single chokepoint where a per-org tenant override is layered over the
 * global-effective value, RESTRICT-ONLY: the effective rule can only be as strict as, or stricter
 * than, the global floor. The security invariant (M-NO-LOOSEN) lives here and nowhere else — a
 * validated-but-loosening tenant row cannot loosen anything, because the clamp mathematically
 * cannot produce a looser result.
 *
 * <p>Global-effective comes from the P5b accessors ({@code g.enabled()}/{@code g.mode()}) and the
 * {@link GuardrailSettings} param reads — those stay "global" and untouched. This resolver reads
 * the {@link GuardrailTenantSettings} override for the request's org and clamps. Read-order per
 * facet (from the rule code): enabled = OR (ON is stricter); mode = enforce-wins; numeric caps =
 * MIN (lower is stricter, monotonic — {@code max-response-tokens} 0 = block-all = strictest, NOT
 * uncapped); allow-list = INTERSECTION (narrower is stricter, empty = universe).
 *
 * <p>The operator's per-rule {@code tenant_policy} gates it: {@code locked} → the tenant row is
 * ignored (effective = global); {@code tighten_only} (default) → the clamp applies;
 * {@code tenant_may_relax} → the clamp LIFTS for that one rule and the tenant value wins outright.
 */
@Component
public class GuardrailResolver {

    private static final String LOCKED = "locked";
    private static final String RELAX = "tenant_may_relax";

    private final GuardrailSettings global;
    private final GuardrailTenantSettings tenant;

    public GuardrailResolver(GuardrailSettings global, GuardrailTenantSettings tenant) {
        this.global = global;
        this.tenant = tenant;
    }

    /** A global-only resolver (empty snapshots, no tenant layer) — for bare-context unit tests. */
    public static GuardrailResolver globalOnly() {
        return new GuardrailResolver(new GuardrailSettings(null), new GuardrailTenantSettings(null));
    }

    // ── enabled: OR (tenant can turn ON a global-off rule; never OFF a global-on one) ──

    public boolean effectiveEnabled(Guardrail g, boolean globalEnabled, String tenantId) {
        return enabledAlong(g.name(), globalEnabled, overridesFor(g.name(), tenantId));
    }

    /** The path-walking entry point. Distinct name, not an overload: a caller passing a null
     *  literal would otherwise be ambiguous, and an explicit name says which mechanism is in use. */
    public boolean effectiveEnabledAt(Guardrail g, boolean globalEnabled,
                                      dev.pointsman.gateway.core.scope.ScopePath path) {
        return enabledAlong(g.name(), globalEnabled, overridesAlong(g.name(), path));
    }

    private boolean enabledAlong(String rule, boolean globalEnabled, List<Along> along) {
        boolean result = globalEnabled;
        for (Along a : along) {
            result = mayRelax(a.level(), rule) ? a.override().enabled() : (result || a.override().enabled());
        }
        return result;
    }

    // ── mode: enforce-wins (tenant can upgrade monitor→enforce; never downgrade) ──

    public GuardrailMode effectiveMode(Guardrail g, GuardrailMode globalMode, String tenantId) {
        return modeAlong(g.name(), globalMode, overridesFor(g.name(), tenantId));
    }

    public GuardrailMode effectiveModeAt(Guardrail g, GuardrailMode globalMode,
                                         dev.pointsman.gateway.core.scope.ScopePath path) {
        return modeAlong(g.name(), globalMode, overridesAlong(g.name(), path));
    }

    private GuardrailMode modeAlong(String rule, GuardrailMode globalMode, List<Along> along) {
        GuardrailMode result = globalMode;
        for (Along a : along) {
            result = mayRelax(a.level(), rule) ? a.override().mode() : stricter(result, a.override().mode());
        }
        return result;
    }

    /**
     * GR-1 (Ruling R): the per-rule {@code fail_open_on_error} override — an operator's conscious,
     * per-rule risk acceptance that an ENFORCE rule which cannot run should fail open anyway.
     * Read from the GLOBAL settings row ONLY, by design: fail behavior is the operator's risk
     * decision, and letting a tenant row flip it would be a tenant LOOSENING enforcement — the exact
     * direction the P5c clamp forbids. Default {@code false} (Ruling R: enforce fails closed).
     */
    public boolean failOpenOnError(String rule) {
        return global.boolParam(rule, "fail_open_on_error", false);
    }

    /** ENFORCE is stricter than MONITOR. */
    private static GuardrailMode stricter(GuardrailMode a, GuardrailMode b) {
        return (a == GuardrailMode.ENFORCE || b == GuardrailMode.ENFORCE)
                ? GuardrailMode.ENFORCE : GuardrailMode.MONITOR;
    }

    // ── numeric caps: MIN (lower = stricter, monotonic; 0 = strictest) ──

    public int effectiveIntParam(String rule, String key, int globalVal, String tenantId) {
        return effectiveIntParam(rule, key, globalVal, tenantId, null);
    }

    /**
     * {@code unsetValue}: the param's declared "not set" marker (null = no sentinel, every value
     * is a value). An unset side is SKIPPED rather than minned, because an unset ceiling is the
     * absence of a rule and not a grant of permission - min(unset=0, 4000) resolved to 0, which
     * for the count rules means unlimited, so an enabled rule with a tenant ceiling could never
     * fire. Tightening is still refused in the direction that matters: with both sides set the
     * clamp is MIN exactly as before.
     */
    public int effectiveIntParam(String rule, String key, int globalVal, String tenantId,
                                 Integer unsetValue) {
        return intAlong(rule, key, globalVal, unsetValue, overridesFor(rule, tenantId));
    }

    public int effectiveIntParamAt(String rule, String key, int globalVal,
                                   dev.pointsman.gateway.core.scope.ScopePath path, Integer unsetValue) {
        return intAlong(rule, key, globalVal, unsetValue, overridesAlong(rule, path));
    }

    private int intAlong(String rule, String key, int globalVal, Integer unsetValue,
                         List<Along> along) {
        int result = globalVal;
        for (Along a : along) {
            if (!(a.override().params().get(key) instanceof Number n)) {
                continue;                // a level that sets nothing contributes the identity
            }
            int levelVal = n.intValue();
            if (mayRelax(a.level(), rule)) {
                result = levelVal;
                continue;
            }
            boolean resultUnset = unsetValue != null && unsetValue == result;
            boolean levelUnset = unsetValue != null && unsetValue == levelVal;
            if (resultUnset) {
                result = levelVal;       // no ceiling above: this level's own ceiling stands
            } else if (!levelUnset) {
                result = Math.min(result, levelVal);   // tighten-only
            }
        }
        return result;
    }

    // ── allow-list: INTERSECTION (narrower = stricter, empty = universe) ──

    public Set<String> effectiveStringSetParam(String rule, String key, Set<String> globalVal, String tenantId) {
        return setAlong(rule, key, globalVal, overridesFor(rule, tenantId));
    }

    public Set<String> effectiveStringSetParamAt(String rule, String key, Set<String> globalVal,
                                                 dev.pointsman.gateway.core.scope.ScopePath path) {
        return setAlong(rule, key, globalVal, overridesAlong(rule, path));
    }

    private Set<String> setAlong(String rule, String key, Set<String> globalVal, List<Along> along) {
        Set<String> result = globalVal;
        for (Along a : along) {
            if (!(a.override().params().get(key) instanceof List<?> list)) {
                continue;                     // a level that sets nothing contributes the identity
            }
            Set<String> levelSet = new LinkedHashSet<>();
            for (Object x : list) {
                if (x != null && !x.toString().isBlank()) {
                    levelSet.add(x.toString().trim().toLowerCase(Locale.ROOT));
                }
            }
            if (mayRelax(a.level(), rule)) {
                result = levelSet;
            } else if (result.isEmpty()) {
                result = levelSet;            // above = allow-all -> this level restricts
            } else if (!levelSet.isEmpty()) {
                Set<String> both = new LinkedHashSet<>(result);
                both.retainAll(levelSet);     // never a model an outer level disallowed
                result = both;
            }
        }
        return result;
    }

    /** The tenant override for this rule, or {@code null} when there is none OR the operator has
     *  LOCKED the rule (locked → the tenant row is inert; effective = global). */
    private Override gated(String rule, String tenantId) {
        if (LOCKED.equals(global.tenantPolicyFor(rule))) {
            return null;
        }
        return tenant.forRule(tenantId, rule);
    }

    /** One level's row on the walk: the override, and the KIND of the level it sits at - carried
     *  because the relax ruling is about WHICH level a row is, not where it fell in the list. */
    private record Along(Override override, dev.pointsman.gateway.core.scope.ScopeRef.Kind level) { }

    /**
     * THE WALK: every level's override for this rule, ROOT-FIRST. A level with no row contributes
     * NOTHING - it is simply absent from the list - so a group row whose organisation has no row
     * is not a special case, it composes against the global value exactly as an absent level does.
     *
     * <p>A LOCKED rule yields an empty list: the operator has made every level's row inert.
     */
    private List<Along> overridesAlong(String rule, dev.pointsman.gateway.core.scope.ScopePath path) {
        if (path == null || LOCKED.equals(global.tenantPolicyFor(rule))) {
            return List.of();
        }
        List<dev.pointsman.gateway.core.scope.ScopeRef> refs = path.fromTargetToRoot();
        List<Along> along = new java.util.ArrayList<>(refs.size());
        for (int i = refs.size() - 1; i >= 0; i--) {         // root-first
            Override o = tenant.forScope(refs.get(i).id(), rule);
            if (o != null) {
                along.add(new Along(o, refs.get(i).kind()));
            }
        }
        return along;
    }

    /**
     * The degenerate path the STRING entry point resolves through, so there is ONE resolution
     * mechanism rather than two. An organisation identifier with a row finds the same row the
     * organisation lookup found (a TENANT-level row by construction - {@code forRule} reads the
     * organisation map, which holds only tenant rows). A key identifier or an anonymous salt
     * matches nothing and yields the empty list - exactly what a failed organisation lookup
     * produces today.
     */
    private List<Along> overridesFor(String rule, String tenantId) {
        Override o = gated(rule, tenantId);
        return o == null ? List.of()
                : List.of(new Along(o, dev.pointsman.gateway.core.scope.ScopeRef.Kind.TENANT));
    }

    /**
     * THE RELAX RULING: where the operator's policy lets a TENANT loosen rather than only tighten,
     * that permission stays AT THE TENANT. The operator chose to let the tenant relax; nothing
     * says they chose to let every group relax.
     *
     * <p><b>Keyed on the LEVEL KIND, not the walk index - and the difference is the ruling.</b>
     * The earlier form ({@code index == 0}) granted relax to the outermost level CARRYING A ROW,
     * which equalled the tenant only while nothing could create a group row. The moment one can,
     * index-0 hands a group-only fold the tenant's relax right, and - because every tighten
     * operator is commutative and relax discards the same global either way - a two-row fold
     * under index-0 is order-INDISTINGUISHABLE, which is why the reverse-walk mutation survived.
     * Kind-keyed, the fold is order-dependent exactly where the ruling says it must be: walked
     * root-first, the tenant's relax is applied FIRST and the group tightens what remains;
     * reversed, the tenant's relax would arrive LAST and discard the group's tightening. The pin
     * in {@code GuardrailResolverTest} holds that line red.
     */
    private boolean mayRelax(dev.pointsman.gateway.core.scope.ScopeRef.Kind level, String rule) {
        return level == dev.pointsman.gateway.core.scope.ScopeRef.Kind.TENANT
                && RELAX.equals(global.tenantPolicyFor(rule));
    }
}
