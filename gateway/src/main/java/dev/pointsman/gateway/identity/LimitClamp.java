package dev.pointsman.gateway.identity;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.identity.IdentityAdminService.LimitSpec;
import dev.pointsman.gateway.ratelimit.RateLimitProperties;
import dev.pointsman.gateway.tenancy.AdminException;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Slice 2a — the single chokepoint for hierarchy limits. It resolves a node's <b>parent effective
 * ceiling</b> (the tightest positive cap walking parent → … → org → engine-global) and is the ONE place
 * two things live:
 * <ul>
 *   <li>{@link #clamp} — the write-time restrict-only rule: a node's positive limit may not be SET above
 *       its parent effective ceiling; a violation is a {@code 400} naming the binding ancestor. Called by
 *       every limit-writing path in {@link IdentityAdminService} (the 4 updates + the 3 create paths + the
 *       org create, all before the row is persisted).</li>
 *   <li>{@link #effectiveFor} — the read-time resolution the editor shows: per metric, the node's own set
 *       value, the parent ceiling, and the effective (min-wins) value.</li>
 * </ul>
 *
 * <h2>Why the direction is safe and uniform (the load-bearing invariant)</h2>
 * Enforcement skips a level whose cap is {@code null} or {@code <= 0} and enforces every remaining level
 * INDEPENDENTLY (key ∩ user ∩ app ∩ org ∩ global — a request must pass all). So {@code null = inherit},
 * {@code 0 = unlimited}, and <b>lower positive = stricter</b>, identically for rpm/tpm/budget/concurrency.
 * The clamp mirrors that exactly: it compares only <b>positive</b> proposed values, and a positive child
 * value is bounded by the min positive ancestor cap.
 *
 * <h2>The clamp is honesty, not security (the Slice-2 insight)</h2>
 * Because enforcement is independent-per-level (min-wins by construction), a child stored above its parent
 * is already harmless — the parent's own scope still rejects at the parent cap. Unlike the P5c guardrail
 * clamp (where a loosening row WOULD have loosened enforcement, so a resolve-time clamp was load-bearing
 * security), this clamp exists purely so the UI can't lie: no one sets $500, sees it saved, and believes
 * it applies when $300 actually enforces. The pin is therefore a write-rejection property, not a
 * resolve-time guarantee.
 *
 * <h2>Units</h2>
 * All comparison is normalized to {@link BigDecimal}: rpm/tpm/concurrency as whole numbers, budget in
 * dollars. The engine-global budget cap is stored in micros and divided to dollars here so the whole chain
 * compares in one unit.
 */
@Component
public class LimitClamp {

    private static final BigDecimal MICROS = new BigDecimal(1_000_000);

    private final OrganizationRepository organizations;
    private final AppRepository apps;
    private final UserRepository users;
    private final RateLimitProperties props;
    private final dev.pointsman.gateway.core.store.LimitRuleRepository limitRules;

    public LimitClamp(OrganizationRepository organizations, AppRepository apps, UserRepository users,
                      RateLimitProperties props,
                      dev.pointsman.gateway.core.store.LimitRuleRepository limitRules) {
        this.organizations = organizations;
        this.apps = apps;
        this.users = users;
        this.props = props;
        this.limitRules = limitRules;
    }

    /** One ancestor's caps, re-sourced: rpm/tpm/budget from its RULE rows (the only place they
     *  live since the columns retired), concurrency from its surviving column. The fold and
     *  tighterOf composition above them are UNCHANGED - the clamp reuses its own min-wins
     *  machinery; nothing is duplicated. */
    private Level levelOf(String type, String name, java.util.UUID rowId, Integer concurrency) {
        return new Level(type, name,
                ruleCap(type, "rpm", rowId), ruleCap(type, "tpm", rowId),
                ruleCap(type, "budget", rowId), bd(concurrency));
    }

    private BigDecimal ruleCap(String level, String kind, java.util.UUID rowId) {
        return limitRules.findById(dev.pointsman.gateway.core.store.Derivation.limitRuleId(level, kind, rowId))
                .map(e -> e.toDomain().budget()).orElse(null);
    }

    /** One metric's ceiling: the tightest positive ancestor cap and which level set it ({@code value}
     *  null = the chain caps this metric nowhere). Budget in dollars; rpm/tpm/concurrency whole numbers. */
    public record MetricCeiling(BigDecimal value, String level, String name) {
        static final MetricCeiling NONE = new MetricCeiling(null, null, null);
        boolean caps() { return value != null; }
    }

    /** The parent chain's ceiling for all four metrics. */
    public record Ceilings(MetricCeiling rpm, MetricCeiling tpm, MetricCeiling budget, MetricCeiling concurrency) {}

    /** One metric's resolved view for the editor: the node's own set value, the parent ceiling, and the
     *  effective (min-wins) value that actually bounds a request at this node. */
    public record MetricView(BigDecimal set, BigDecimal effective, BigDecimal ceiling,
                             @JsonProperty("ceiling_source") String ceilingSource) {}

    /** A node's per-metric resolution (the effective-limits read the editor renders).
     *  {@code budget_window} is THE SCOPE'S OWN BUDGET RULE'S window (post-flip: every budget
     *  rides its own calendar window, monthly by the writer's default) - null when no budget is
     *  set. The list-row overloads leave it null (their DTOs carry the window separately). */
    public record EffectiveLimits(MetricView rpm, MetricView tpm,
                                  @JsonProperty("budget_usd") MetricView budget, MetricView concurrency,
                                  @JsonProperty("budget_window") String budgetWindow) {

        public EffectiveLimits(MetricView rpm, MetricView tpm, MetricView budget, MetricView concurrency) {
            this(rpm, tpm, budget, concurrency, null);
        }
    }

    // ── the write clamp ────────────────────────────────────────────────────────────

    /**
     * Reject {@code proposed} if any positive value exceeds its parent effective ceiling. The parent ids
     * are the node's PARENTS (never the node's own row): clamping a user passes its app+org; a key passes
     * its user+app+org; an app passes its org; an org passes none (→ engine-global only). A {@code null}/
     * {@code 0}/negative proposed value is "inherit / no own cap" and is always allowed.
     */
    public void clamp(String nodeLabel, LimitSpec proposed,
                      java.util.UUID parentUserId, java.util.UUID parentAppId, java.util.UUID parentOrgId) {
        Ceilings c = ceilingFor(parentUserId, parentAppId, parentOrgId);
        check(nodeLabel, "RPM", bd(proposed.rpm()), c.rpm(), false);
        check(nodeLabel, "TPM", bd(proposed.tpm()), c.tpm(), false);
        check(nodeLabel, "budget", proposed.budget(), c.budget(), true);
        check(nodeLabel, "concurrency", bd(proposed.concurrency()), c.concurrency(), false);
    }

    /**
     * THE HONESTY HALF FOR QUALIFIED RULES - the same restrict-only rule this clamp has always
     * enforced, extended like-for-like. Composition already supplies the safety: a child rule
     * looser than a composable ancestor's composes away and the tighter ancestor binds, so the
     * loose number would be RECORDED AND NEVER APPLIED - the lying-control defect. Comparable
     * precisely because composition means identical identity: only shape-equal, non-scope-counted
     * rules ({@link dev.pointsman.gateway.core.limit.LimitRule#composesAcrossScopes}) are compared;
     * stacking rules are independent constraints and pass untouched.
     */
    public void clampRule(dev.pointsman.gateway.core.limit.LimitRule proposed,
                          List<AncestorRules> ancestors) {
        for (AncestorRules ancestor : ancestors) {
            for (dev.pointsman.gateway.core.limit.LimitRule rule : ancestor.rules()) {
                if (proposed.composesAcrossScopes(rule)
                        && proposed.budget().compareTo(rule.budget()) > 0) {
                    throw AdminException.badRequest("rule value " + proposed.budget().stripTrailingZeros().toPlainString()
                            + " exceeds the " + ancestor.label() + " rule's "
                            + rule.budget().stripTrailingZeros().toPlainString()
                            + " (rule " + rule.id() + ") - identical-identity rules compose and "
                            + "the tighter ancestor always binds, so the looser number would be "
                            + "recorded and never applied");
                }
            }
        }
    }

    /** One ancestor scope's rules, labelled with the level they come from ("org", "root"). */
    public record AncestorRules(String label, List<dev.pointsman.gateway.core.limit.LimitRule> rules) { }

    private static void check(String node, String metric, BigDecimal proposed, MetricCeiling ceiling, boolean money) {
        if (proposed == null || proposed.compareTo(BigDecimal.ZERO) <= 0) {
            return;   // null / 0 / negative = no own cap (inherit) → always allowed, mirrors enforcement
        }
        if (!ceiling.caps() || proposed.compareTo(ceiling.value()) <= 0) {
            return;   // no parent cap, or within it
        }
        throw AdminException.badRequest(node + " " + metric + " " + fmt(proposed, money)
                + " exceeds the effective ceiling " + fmt(ceiling.value(), money)
                + " (" + ceiling.level() + " " + ceiling.name() + ")");
    }

    // ── the effective-limits read ────────────────────────────────────────────────────

    /** Resolve a node's own limits against its parent chain: set + ceiling + effective (min-wins) per metric. */
    public EffectiveLimits effectiveFor(LimitSpec own,
                                        java.util.UUID parentUserId, java.util.UUID parentAppId, java.util.UUID parentOrgId) {
        return effectiveWith(ceilingFor(parentUserId, parentAppId, parentOrgId), own);
    }

    /**
     * Resolve one row's own limits against an ALREADY-COMPUTED parent ceiling. This is the O(page) seam for
     * the list endpoints: a page of children shares one parent, so the controller walks {@link #ceilingFor}
     * ONCE for the page and calls this per row — never a chain walk per row. The column reads this server
     * value; it is the single source, so the displayed effective cannot drift from what enforces.
     */
    public EffectiveLimits effectiveWith(Ceilings c, Integer rpm, Integer tpm, BigDecimal budget, Integer concurrency) {
        return new EffectiveLimits(
                view(bd(rpm), c.rpm()),
                view(bd(tpm), c.tpm()),
                view(budget, c.budget()),
                view(bd(concurrency), c.concurrency()));
    }

    public EffectiveLimits effectiveWith(Ceilings c, LimitSpec own) {
        EffectiveLimits e = effectiveWith(c, own.rpm(), own.tpm(), own.budget(), own.concurrency());
        return own.budgetWindow() == null ? e
                : new EffectiveLimits(e.rpm(), e.tpm(), e.budget(), e.concurrency(),
                        own.budgetWindow().name());
    }

    private static MetricView view(BigDecimal set, MetricCeiling ceiling) {
        return new MetricView(set, tighterOf(set, ceiling.value()), ceiling.value(),
                ceiling.caps() ? ceiling.level() : null);
    }

    /**
     * The min-wins effective of a node's OWN cap against its parent's already-resolved effective ceiling —
     * the single budget-resolution primitive used by BOTH the per-entity resolver ({@link #view}) and
     * Slice 3's bulk topological sweep. Because a node's ceiling equals its nearest present parent's
     * <em>effective</em> (which already folds that parent's chain), composing this over org→app→user→key is
     * byte-identical to a full per-entity walk — so the ops view can never disagree with the drill column
     * (M-SWEEP-MATCHES-CLAMP). A non-positive own value (null/≤0) means "no own cap → inherit the parent";
     * a {@code null} result = uncapped.
     */
    public static BigDecimal tighterOf(BigDecimal ownSet, BigDecimal parentEffective) {
        BigDecimal own = (ownSet != null && ownSet.compareTo(BigDecimal.ZERO) > 0) ? ownSet : null;   // ≤0 = no own cap
        if (own == null) {
            return parentEffective;   // inherit → whatever the parent chain caps at (may be null → uncapped)
        }
        if (parentEffective == null) {
            return own;               // own cap, no ancestor cap
        }
        return own.min(parentEffective);   // min-wins — the tighter of own and the parent's effective
    }

    // ── the shared chain walk ──────────────────────────────────────────────────────

    /** The parent chain's ceiling per metric: the tightest POSITIVE cap over {user?, app?, org?, global}. */
    public Ceilings ceilingFor(java.util.UUID parentUserId, java.util.UUID parentAppId, java.util.UUID parentOrgId) {
        List<Level> levels = ancestors(parentUserId, parentAppId, parentOrgId);
        return foldAll(levels);
    }

    /**
     * As {@link #ceilingFor} but folding PRE-FETCHED ancestors — no repository lookups. For the Slice 3c
     * org-users resolution, where a page of users spans many apps: the caller batch-fetches the distinct
     * parents ONCE, then folds each user's chain in memory. Nullable levels are skipped; global always caps.
     */
    public Ceilings ceilingFrom(User parentUser, App parentApp, Organization parentOrg) {
        List<Level> levels = new ArrayList<>(4);
        if (parentUser != null) {
            levels.add(levelOf("user", parentUser.getEmail(), parentUser.getId(),
                    parentUser.getConcurrencyLimit()));
        }
        if (parentApp != null) {
            levels.add(levelOf("app", parentApp.getName(), parentApp.getId(),
                    parentApp.getConcurrencyLimit()));
        }
        if (parentOrg != null) {
            levels.add(levelOf("org", parentOrg.getName(), parentOrg.getId(),
                    parentOrg.getConcurrencyLimit()));
        }
        levels.add(globalLevel());
        return foldAll(levels);
    }

    /**
     * Slice 3c — per-user ceilings for a page of ORG-scoped users that hang off many different apps, in
     * O(page): batch-fetch the distinct apps + the one org ONCE, then fold each user's chain in memory
     * ({@link #ceilingFrom}). Two queries for the whole page, zero per-row. An org-direct user (no app)
     * folds org → global; an app-scoped user folds app → org → global.
     */
    public java.util.Map<java.util.UUID, Ceilings> ceilingsForOrgUsers(List<User> pageUsers, java.util.UUID orgId) {
        List<java.util.UUID> appIds = pageUsers.stream()
                .map(User::getAppId).filter(java.util.Objects::nonNull).distinct().toList();
        java.util.Map<java.util.UUID, App> appMap = new java.util.HashMap<>();
        apps.findAllById(appIds).forEach(a -> appMap.put(a.getId(), a));
        Organization org = organizations.findById(orgId).orElse(null);
        java.util.Map<java.util.UUID, Ceilings> out = new java.util.HashMap<>();
        for (User u : pageUsers) {
            App parentApp = u.getAppId() != null ? appMap.get(u.getAppId()) : null;
            out.put(u.getId(), ceilingFrom(null, parentApp, org));
        }
        return out;
    }

    private Ceilings foldAll(List<Level> levels) {
        return new Ceilings(fold(levels, Level::rpm), fold(levels, Level::tpm),
                fold(levels, Level::budget), fold(levels, Level::concurrency));
    }

    /** One ancestor's positive caps (null where that ancestor sets no cap for the metric). */
    private record Level(String type, String name, BigDecimal rpm, BigDecimal tpm, BigDecimal budget, BigDecimal concurrency) {}

    private List<Level> ancestors(java.util.UUID parentUserId, java.util.UUID parentAppId, java.util.UUID parentOrgId) {
        List<Level> levels = new ArrayList<>(4);
        if (parentUserId != null) {
            users.findById(parentUserId).ifPresent(u -> levels.add(
                    levelOf("user", u.getEmail(), u.getId(), u.getConcurrencyLimit())));
        }
        if (parentAppId != null) {
            apps.findById(parentAppId).ifPresent(a -> levels.add(
                    levelOf("app", a.getName(), a.getId(), a.getConcurrencyLimit())));
        }
        if (parentOrgId != null) {
            organizations.findById(parentOrgId).ifPresent(o -> levels.add(
                    levelOf("org", o.getName(), o.getId(), o.getConcurrencyLimit())));
        }
        // engine-global is the top of every chain (null caps = no global scope, harmlessly skipped)
        levels.add(globalLevel());
        return levels;
    }

    /** The engine-global level — the top of every chain (Slice 3c: shared by {@link #ancestors} + {@link #ceilingFrom}). */
    private Level globalLevel() {
        return new Level("global", "engine global",
                bd(props.getGlobalRpm()), bd(props.getGlobalTpm()),
                micros(props.getGlobalBudgetMicros()), bd(props.getGlobalConcurrency()));
    }

    /** min-of-positive across the chain: a level caps the metric only if its value is {@code > 0}
     *  (mirrors enforcement's skip of null/≤0); the tightest such value wins, carrying its source. */
    private static MetricCeiling fold(List<Level> levels, Function<Level, BigDecimal> pick) {
        MetricCeiling best = MetricCeiling.NONE;
        for (Level lvl : levels) {
            BigDecimal v = pick.apply(lvl);
            if (v != null && v.compareTo(BigDecimal.ZERO) > 0 && (!best.caps() || v.compareTo(best.value()) < 0)) {
                best = new MetricCeiling(v, lvl.type(), lvl.name());
            }
        }
        return best;
    }

    // ── unit helpers ────────────────────────────────────────────────────────────────

    private static BigDecimal bd(Integer v) { return v == null ? null : BigDecimal.valueOf(v); }
    private static BigDecimal bd(Long v) { return v == null ? null : BigDecimal.valueOf(v); }
    private static BigDecimal micros(Long m) { return m == null ? null : new BigDecimal(m).divide(MICROS); }

    private static String fmt(BigDecimal v, boolean money) {
        return money ? "$" + v.stripTrailingZeros().toPlainString() : v.toBigInteger().toString();
    }
}
