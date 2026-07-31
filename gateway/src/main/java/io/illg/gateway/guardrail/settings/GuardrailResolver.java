package io.illg.gateway.guardrail.settings;

import io.illg.gateway.guardrail.Guardrail;
import io.illg.gateway.guardrail.GuardrailMode;
import io.illg.gateway.guardrail.settings.GuardrailTenantSettings.Override;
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
                                      io.illg.gateway.core.scope.ScopePath path) {
        return enabledAlong(g.name(), globalEnabled, overridesAlong(g.name(), path));
    }

    private boolean enabledAlong(String rule, boolean globalEnabled, List<Override> along) {
        boolean result = globalEnabled;
        for (int i = 0; i < along.size(); i++) {
            result = mayRelaxAt(i, rule) ? along.get(i).enabled() : (result || along.get(i).enabled());
        }
        return result;
    }

    // ── mode: enforce-wins (tenant can upgrade monitor→enforce; never downgrade) ──

    public GuardrailMode effectiveMode(Guardrail g, GuardrailMode globalMode, String tenantId) {
        return modeAlong(g.name(), globalMode, overridesFor(g.name(), tenantId));
    }

    public GuardrailMode effectiveModeAt(Guardrail g, GuardrailMode globalMode,
                                         io.illg.gateway.core.scope.ScopePath path) {
        return modeAlong(g.name(), globalMode, overridesAlong(g.name(), path));
    }

    private GuardrailMode modeAlong(String rule, GuardrailMode globalMode, List<Override> along) {
        GuardrailMode result = globalMode;
        for (int i = 0; i < along.size(); i++) {
            result = mayRelaxAt(i, rule) ? along.get(i).mode() : stricter(result, along.get(i).mode());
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
                                   io.illg.gateway.core.scope.ScopePath path, Integer unsetValue) {
        return intAlong(rule, key, globalVal, unsetValue, overridesAlong(rule, path));
    }

    private int intAlong(String rule, String key, int globalVal, Integer unsetValue,
                         List<Override> along) {
        int result = globalVal;
        for (int i = 0; i < along.size(); i++) {
            if (!(along.get(i).params().get(key) instanceof Number n)) {
                continue;                // a level that sets nothing contributes the identity
            }
            int levelVal = n.intValue();
            if (mayRelaxAt(i, rule)) {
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
                                                 io.illg.gateway.core.scope.ScopePath path) {
        return setAlong(rule, key, globalVal, overridesAlong(rule, path));
    }

    private Set<String> setAlong(String rule, String key, Set<String> globalVal, List<Override> along) {
        Set<String> result = globalVal;
        for (int i = 0; i < along.size(); i++) {
            if (!(along.get(i).params().get(key) instanceof List<?> list)) {
                continue;                     // a level that sets nothing contributes the identity
            }
            Set<String> levelSet = new LinkedHashSet<>();
            for (Object x : list) {
                if (x != null && !x.toString().isBlank()) {
                    levelSet.add(x.toString().trim().toLowerCase(Locale.ROOT));
                }
            }
            if (mayRelaxAt(i, rule)) {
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

    /**
     * THE WALK: every level's override for this rule, ROOT-FIRST. A level with no row contributes
     * NOTHING - it is simply absent from the list - so a group row whose organisation has no row
     * is not a special case, it composes against the global value exactly as an absent level does.
     *
     * <p>A LOCKED rule yields an empty list: the operator has made every level's row inert.
     */
    private List<Override> overridesAlong(String rule, io.illg.gateway.core.scope.ScopePath path) {
        if (path == null || LOCKED.equals(global.tenantPolicyFor(rule))) {
            return List.of();
        }
        List<io.illg.gateway.core.scope.ScopeRef> refs = path.fromTargetToRoot();
        List<Override> along = new java.util.ArrayList<>(refs.size());
        for (int i = refs.size() - 1; i >= 0; i--) {         // root-first
            Override o = tenant.forScope(refs.get(i).id(), rule);
            if (o != null) {
                along.add(o);
            }
        }
        return along;
    }

    /**
     * The degenerate path the STRING entry point resolves through, so there is ONE resolution
     * mechanism rather than two. An organisation identifier with a row finds the same row the
     * organisation lookup found, because every settings row was backfilled with the scope derived
     * from its organisation. A key identifier or an anonymous salt matches nothing and yields the
     * empty list - exactly what a failed organisation lookup produces today.
     */
    private List<Override> overridesFor(String rule, String tenantId) {
        Override o = gated(rule, tenantId);
        return o == null ? List.of() : List.of(o);
    }

    /**
     * THE RELAX RULING: where the operator's policy lets a TENANT loosen rather than only tighten,
     * that permission stays AT THE TENANT. Index 0 is the outermost level carrying a row; deeper
     * levels may only tighten, whatever the policy says. The operator chose to let the tenant
     * relax; nothing says they chose to let every group relax.
     *
     * <p><b>THIS INDEX IS THE ONLY ORDER-DEPENDENT THING IN THE FOLD, AND IT IS UNPINNED.</b>
     * Reversing the walk to leaf-first was run as a mutation and SURVIVED every pin, because every
     * composition operator here is commutative - min, set intersection, OR and stricter() give the
     * same answer in any order. Order matters ONLY here: leaf-first would make index 0 the GROUP,
     * so a policy granting the TENANT the right to relax would hand it to a group instead.
     *
     * <p>No pin covers that today because the hazard is UNREACHABLE - nothing can create a
     * group-scoped row, so no fold ever has two levels. It becomes reachable the moment something
     * can, and THAT commit owes this pin along with the setup it needs: a rule whose policy is
     * tenant_may_relax, with rows at both the tenant and the group.
     */
    private boolean mayRelaxAt(int index, String rule) {
        return index == 0 && RELAX.equals(global.tenantPolicyFor(rule));
    }
}
