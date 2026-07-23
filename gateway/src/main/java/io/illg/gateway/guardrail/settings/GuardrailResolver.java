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
        Override o = gated(g.name(), tenantId);
        if (o == null) {
            return globalEnabled;
        }
        String policy = global.tenantPolicyFor(g.name());
        return RELAX.equals(policy) ? o.enabled() : (globalEnabled || o.enabled());
    }

    // ── mode: enforce-wins (tenant can upgrade monitor→enforce; never downgrade) ──

    public GuardrailMode effectiveMode(Guardrail g, GuardrailMode globalMode, String tenantId) {
        Override o = gated(g.name(), tenantId);
        if (o == null) {
            return globalMode;
        }
        String policy = global.tenantPolicyFor(g.name());
        if (RELAX.equals(policy)) {
            return o.mode();
        }
        return stricter(globalMode, o.mode());   // ENFORCE wins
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
        Override o = gated(rule, tenantId);
        if (o == null || !(o.params().get(key) instanceof Number n)) {
            return globalVal;
        }
        if (RELAX.equals(global.tenantPolicyFor(rule))) {
            return n.intValue();
        }
        return Math.min(globalVal, n.intValue());   // tighten-only: tenant can only lower
    }

    // ── allow-list: INTERSECTION (narrower = stricter, empty = universe) ──

    public Set<String> effectiveStringSetParam(String rule, String key, Set<String> globalVal, String tenantId) {
        Override o = gated(rule, tenantId);
        if (o == null || !(o.params().get(key) instanceof List<?> list)) {
            return globalVal;
        }
        Set<String> tenantSet = new LinkedHashSet<>();
        for (Object x : list) {
            if (x != null && !x.toString().isBlank()) {
                tenantSet.add(x.toString().trim().toLowerCase(Locale.ROOT));
            }
        }
        if (RELAX.equals(global.tenantPolicyFor(rule))) {
            return tenantSet;
        }
        // INTERSECTION with empty = universe: a tenant may only NARROW what's allowed
        if (globalVal.isEmpty()) {
            return tenantSet;                 // global = allow-all → tenant restricts to its set
        }
        if (tenantSet.isEmpty()) {
            return globalVal;                 // tenant = allow-all → adds no restriction
        }
        Set<String> both = new LinkedHashSet<>(globalVal);
        both.retainAll(tenantSet);            // never a model global disallowed
        return both;
    }

    /** The tenant override for this rule, or {@code null} when there is none OR the operator has
     *  LOCKED the rule (locked → the tenant row is inert; effective = global). */
    private Override gated(String rule, String tenantId) {
        if (LOCKED.equals(global.tenantPolicyFor(rule))) {
            return null;
        }
        return tenant.forRule(tenantId, rule);
    }
}
