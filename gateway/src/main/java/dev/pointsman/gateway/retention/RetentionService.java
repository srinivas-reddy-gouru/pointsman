package dev.pointsman.gateway.retention;

import dev.pointsman.gateway.ratelimit.ManifestRetention;
import dev.pointsman.gateway.ratelimit.RateLimitProperties;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Retention-a: the ONE owner of data retention across the prunable tables (three at retention-a,
 * guardrail_events at retention-c, cache_hit_samples at the launch-board close-out). One job, one set of
 * cutoff rules — the predecessor ({@code DecisionLogger.prune()}, a second independent deleter on
 * {@code decision_log}) retired in the same commit, so the table never has two owners that can drift
 * and never has zero.
 *
 * <p><b>Six tables today; the three ruled at Phase-0 first</b> (guardrail_events and
 * cache_hit_samples follow below with their own rules; provider_dispatches, V52, follows
 * usage_events' operator-only billing window because it is evidence for the same requests):
 * <ul>
 *   <li><b>{@code usage_events}</b> — the billable-request ledger. Operator-ONLY knob
 *       ({@code pointsman.retention.usage-events-days}, default 730, hard floor 365 enforced at boot):
 *       a tenant must not be able to shorten the operator's billing record. You can loosen retention
 *       later; you cannot un-delete a billing row.</li>
 *   <li><b>{@code decision_log}</b> — per-tenant via the {@code tenant} column (org uuid as text), but
 *       CAPPED: effective = {@code min(tenant retention_days ?? default, pointsman.decision-log.retention-days)}.
 *       The cap (default 30) is the repurposed knob of the retired prune, and it is load-bearing: the P6a
 *       index ruling and the P6c probe were proven against a 30-day table (V22's comment says so). Raising
 *       it is a deliberate operator act, never a tenant side effect. Cap ≤ 0 = uncapped (the old
 *       "disabled" semantics, now meaning the tenant value governs alone).</li>
 *   <li><b>{@code budget_rollup}</b> — per-tenant via the denormalized {@code org_id}, UNCAPPED (display
 *       aggregates, bounded rows per window), with the live-period guard: the CURRENT tumbling window's
 *       rows are never deleted regardless of cutoff. The guard is genuinely reachable — with a 30-day
 *       retention and the floor of a ~31-day-old window boundary, {@code cutoff > windowStart} can hold
 *       for the window the sweep is actively writing. Blast radius of an error here is honest-to-state:
 *       a display gap, not an enforcement break (enforcement reads Redis counters, never this table).</li>
 *   <li><b>{@code guardrail_events}</b> (retention-c) — PER-ACTION retention, OPERATOR-only knobs
 *       (no tenant dimension by design: guardrail evidence is the operator's record ABOUT tenant
 *       traffic, and a tenant shortening it would age out the evidence of their own blocked traffic —
 *       loosening under a different name). Three durability classes over six known action values:
 *       <ul>
 *         <li><b>compliance</b> ({@code block}, {@code redact}, plus their verdict-explaining
 *             evidence {@code moderation_categories} and {@code webhook_reason}) —
 *             {@code pointsman.retention.guardrail-compliance-days}, default 365, boot floor
 *             {@value #GUARDRAIL_COMPLIANCE_FLOOR_DAYS}: the table's own Javadoc promises "show me
 *             every PII redaction last month" — you cannot un-delete a compliance record.
 *             <b>Consequence, stated rather than discovered:</b> floor == default makes this knob
 *             ONE-DIRECTIONAL — an operator can lengthen, never shorten. That is the right posture
 *             for an un-deletable record; a jurisdiction requiring SHORTER retention has no config
 *             path here by design — that would be a ruling, not a setting.</li>
 *         <li><b>flag</b> — {@code pointsman.retention.guardrail-flag-days}, default 90, boot floor
 *             {@value #GUARDRAIL_WINDOW_FLOOR_DAYS}: the volume tier; its consumer is the guardrails
 *             page's rollout aggregate, weeks not years.</li>
 *         <li><b>degraded</b> — {@code pointsman.retention.guardrail-degraded-days}, default 90, same
 *             floor: rare (sampling-exempt), consumed by the health page's windows.</li>
 *       </ul>
 *       The {@value #GUARDRAIL_WINDOW_FLOOR_DAYS}-day floor is DERIVED from the health endpoint's
 *       maximum offered window (720h) — retention purging inside an offered window would make the
 *       page lie by omission in the reassuring direction. The relationship is pinned mechanically
 *       against the endpoint's constant (the coupling test), so raising the window reddens until
 *       the floors are raised deliberately. UNKNOWN/future action values fall into a catch-all
 *       purged at compliance days — a new action must never become silently immortal (the
 *       close-the-category rule, applied to the purge itself).</li>
 * </ul>
 *
 * <p><b>Rows belonging to no known org</b> (null tenant / null org_id / an org since deleted) are
 * operator-scope: they take the gateway default (capped, for decision_log).
 *
 * <p><b>Mechanics:</b> deletes are batched ({@code id IN (SELECT … LIMIT n)} for the id-keyed tables,
 * row-value {@code IN} on the composite PK for budget_rollup — both portable across the H2 test engine
 * and Postgres), each batch its own short transaction, loop-until-empty — so a run is idempotent and a
 * crash mid-run resumes harmlessly next night. Logs carry COUNTS only, never row contents (invariant #5).
 * {@code report-only: true} runs the same predicates as {@code COUNT(*)} and deletes nothing.
 */
@Service
public class RetentionService {

    private static final Logger log = LoggerFactory.getLogger(RetentionService.class);

    /** The tenant floor (reject below, never clamp): pinned to the longest dashboard read window
     *  (the P6c convergence view reads 30 days). A semantic constant, not a knob. */
    public static final int TENANT_FLOOR_DAYS = 30;

    /** The operator billing floor: a misconfigured knob below this refuses to BOOT (fail-fast is the
     *  config-time form of reject-not-clamp — a silently raised value would be configured ≠ effective). */
    public static final int USAGE_EVENTS_FLOOR_DAYS = 365;

    /** Retention-b: the tenant retention CEILING's floor-of-sanity — the ceiling exists because
     *  lengthening is LOOSENING (more tenant data on the operator's storage: {@code budget_rollup}
     *  is per-entity-per-window on a 1-day window, so retention is the only bound on its window
     *  count). Reject-not-clamp above {@code pointsman.retention.tenant-max-days} (default 3650). */
    public static final int TENANT_MAX_DAYS_DEFAULT = 3650;

    /** Retention-c: the guardrail compliance floor (block/redact + their evidence rows). Equal to
     *  its default — the knob is one-directional by design (see the class Javadoc). */
    public static final int GUARDRAIL_COMPLIANCE_FLOOR_DAYS = 365;

    /** Retention-c: the floor for flag/degraded rows — derived from the health endpoint's maximum
     *  offered window (720h = 30d); the coupling pin asserts the relationship against the
     *  endpoint's own constant, so neither side can drift alone. */
    public static final int GUARDRAIL_WINDOW_FLOOR_DAYS = 30;

    /** The six known action values, partitioned into the three durability classes. Anything NOT in
     *  the union falls to the catch-all at compliance days — never silently immortal. */
    private static final String COMPLIANCE_ACTIONS = "'block','redact','moderation_categories','webhook_reason'";
    private static final String ALL_KNOWN_ACTIONS = COMPLIANCE_ACTIONS + ",'flag','degraded'";

    private final JdbcTemplate jdbc;
    private final long windowMillis;
    private final int tenantDefaultDays;
    private final int usageEventsDays;
    private final int decisionLogCapDays;
    private final int batchSize;
    private final boolean reportOnly;
    private final int guardrailComplianceDays;
    private final int guardrailFlagDays;
    private final int guardrailDegradedDays;
    private final int tenantMaxDays;
    private final int cacheSamplesDays;
    private final MeterRegistry meters;

    public RetentionService(JdbcTemplate jdbc, MeterRegistry meters,
                            RateLimitProperties rateLimitProps,
                            @Value("${pointsman.retention.tenant-default-days:365}") int tenantDefaultDays,
                            @Value("${pointsman.retention.usage-events-days:730}") int usageEventsDays,
                            @Value("${pointsman.decision-log.retention-days:30}") int decisionLogCapDays,
                            @Value("${pointsman.retention.batch-size:10000}") int batchSize,
                            @Value("${pointsman.retention.report-only:false}") boolean reportOnly,
                            @Value("${pointsman.retention.guardrail-compliance-days:365}") int guardrailComplianceDays,
                            @Value("${pointsman.retention.guardrail-flag-days:90}") int guardrailFlagDays,
                            @Value("${pointsman.retention.guardrail-degraded-days:90}") int guardrailDegradedDays,
                            @Value("${pointsman.retention.tenant-max-days:3650}") int tenantMaxDays,
                            @Value("${pointsman.retention.cache-samples-days:30}") int cacheSamplesDays) {
        if (usageEventsDays < USAGE_EVENTS_FLOOR_DAYS) {
            throw new IllegalStateException("pointsman.retention.usage-events-days=" + usageEventsDays
                    + " is below the billing floor of " + USAGE_EVENTS_FLOOR_DAYS
                    + " — refusing to boot rather than silently raising it (you can loosen retention later; "
                    + "you cannot un-delete a billing record)");
        }
        if (tenantDefaultDays < TENANT_FLOOR_DAYS) {
            throw new IllegalStateException("pointsman.retention.tenant-default-days=" + tenantDefaultDays
                    + " is below the tenant floor of " + TENANT_FLOOR_DAYS
                    + " (the longest dashboard read window) — refusing to boot rather than silently raising it");
        }
        if (guardrailComplianceDays < GUARDRAIL_COMPLIANCE_FLOOR_DAYS) {
            throw new IllegalStateException("pointsman.retention.guardrail-compliance-days=" + guardrailComplianceDays
                    + " is below the compliance floor of " + GUARDRAIL_COMPLIANCE_FLOOR_DAYS
                    + " — refusing to boot: you cannot un-delete a compliance record (this knob is "
                    + "one-directional by design; a shorter-retention requirement is a ruling, not a setting)");
        }
        if (guardrailFlagDays < GUARDRAIL_WINDOW_FLOOR_DAYS) {
            throw new IllegalStateException("pointsman.retention.guardrail-flag-days=" + guardrailFlagDays
                    + " is below the read-window floor of " + GUARDRAIL_WINDOW_FLOOR_DAYS
                    + " (the health endpoint offers a 30-day window; purging inside it would make the "
                    + "page lie by omission) — refusing to boot rather than silently raising it");
        }
        if (guardrailDegradedDays < GUARDRAIL_WINDOW_FLOOR_DAYS) {
            throw new IllegalStateException("pointsman.retention.guardrail-degraded-days=" + guardrailDegradedDays
                    + " is below the read-window floor of " + GUARDRAIL_WINDOW_FLOOR_DAYS
                    + " (the health endpoint offers a 30-day window; purging inside it would make the "
                    + "page lie by omission) — refusing to boot rather than silently raising it");
        }
        if (tenantMaxDays < TENANT_FLOOR_DAYS) {
            throw new IllegalStateException("pointsman.retention.tenant-max-days=" + tenantMaxDays
                    + " is below the tenant floor of " + TENANT_FLOOR_DAYS
                    + " — the ceiling cannot sit under the floor; refusing to boot");
        }
        if (batchSize <= 0) {
            // Review finding 8.11: batchedDelete repeats while a batch came back full, and a batch
            // of zero comes back full (0 == 0) after deleting nothing - the nightly purge thread
            // would spin at 02:00 forever with no error anywhere. The floors above refuse rather
            // than clamp, and so does this.
            throw new IllegalStateException("pointsman.retention.batch-size=" + batchSize
                    + " must be positive - a batch of zero deletes nothing and the purge loop (repeat "
                    + "while the last batch was full) would never end; refusing to boot rather than "
                    + "wedging the nightly purge thread");
        }
        if (tenantDefaultDays > tenantMaxDays) {
            throw new IllegalStateException("pointsman.retention.tenant-default-days=" + tenantDefaultDays
                    + " exceeds pointsman.retention.tenant-max-days=" + tenantMaxDays
                    + " — every defaulted org would violate the ceiling; refusing to boot");
        }
        this.jdbc = jdbc;
        this.meters = meters;
        this.windowMillis = rateLimitProps.getBudgetWindowMillis();
        this.tenantDefaultDays = tenantDefaultDays;
        this.usageEventsDays = usageEventsDays;
        this.decisionLogCapDays = decisionLogCapDays;
        this.batchSize = batchSize;
        this.reportOnly = reportOnly;
        this.guardrailComplianceDays = guardrailComplianceDays;
        this.guardrailFlagDays = guardrailFlagDays;
        this.guardrailDegradedDays = guardrailDegradedDays;
        this.tenantMaxDays = tenantMaxDays;
        this.cacheSamplesDays = cacheSamplesDays;
    }

    // ── retention-b: the effective projection (ONE owner for the cap rule — the same reason
    //    the purge has one owner; the read endpoint reuses these, never re-derives) ─────────

    /** The routing-decisions effective: the resolved min, whether the cap bit, and the cap value
     *  (null when uncapped — {@code cap ≤ 0} means the tenant value governs alone). */
    public record DecisionEffective(int days, boolean capped, Integer capDays) { }

    public DecisionEffective effectiveDecisionRetention(Integer tenantConfiguredDays) {
        int tenant = tenantConfiguredDays != null ? tenantConfiguredDays : tenantDefaultDays;
        return new DecisionEffective(capDecisionLog(tenant),
                decisionLogCapDays > 0 && decisionLogCapDays < tenant,
                decisionLogCapDays > 0 ? decisionLogCapDays : null);
    }

    public int tenantDefaultDays() { return tenantDefaultDays; }
    public int tenantMaxDays() { return tenantMaxDays; }
    public int usageEventsDays() { return usageEventsDays; }
    public int guardrailComplianceDays() { return guardrailComplianceDays; }
    public int guardrailFlagDays() { return guardrailFlagDays; }
    public int guardrailDegradedDays() { return guardrailDegradedDays; }

    /** Per-run counts (rows deleted, or rows that WOULD be deleted under report-only). */
    public record RunReport(long usageEvents, long providerDispatches, long decisionLog, long budgetRollup,
                            long guardrailEvents, long cacheHitSamples, boolean reportOnly) {
        public long total() {
            return usageEvents + providerDispatches + decisionLog + budgetRollup + guardrailEvents + cacheHitSamples;
        }
    }

    /** The nightly driver. Failures are logged and retried next night — retention is maintenance, and a
     *  missed night costs one day of extra storage, never correctness (cutoffs are absolute, not relative
     *  to the last run — that is what makes the job idempotent). */
    @Scheduled(cron = "${pointsman.retention.cron:0 40 3 * * *}")
    public void nightly() {
        // M-4: ONE instance purges. All N used to start the same five batched-delete loops at the
        // same instant - correct by idempotence, but N-way row-lock contention on usage_events and
        // an N-fold gateway.retention.purged_rows that no operator could read. A losing instance
        // counts and says nothing (see SharedJobLock).
        Runnable body = () -> {
            try {
                purge(Instant.now());
            } catch (RuntimeException e) {
                log.warn("retention purge failed (maintenance; next night retries): {}", e.toString());
            }
        };
        if (jobLock == null) {
            body.run();   // hand-built fixtures: no lock, single instance
            return;
        }
        jobLock.runExclusively("retention-purge", body);
    }

    /** M-4's lock; setter-injected so the hand-built fixtures keep their constructor. */
    private volatile dev.pointsman.gateway.config.SharedJobLock jobLock;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setJobLock(dev.pointsman.gateway.config.SharedJobLock jobLock) {
        this.jobLock = jobLock;
    }

    /**
     * One purge pass at {@code now} (a parameter, not a clock read — the deterministic test seam).
     * Order is deliberate: usage_events first (largest), then provider_dispatches (the same billing
     * window), then decision_log, then budget_rollup, then guardrail_events, then cache_hit_samples.
     */
    public RunReport purge(Instant now) {
        boolean manifest = reservationManifestPresent();
        long usage = purgeUsageEvents(now, manifest);
        long dispatches = purgeProviderDispatches(now, manifest);
        long decisions = purgeDecisionLog(now);
        long rollup = purgeBudgetRollup(now);
        long guardrails = purgeGuardrailEvents(now);
        long samples = purgeCacheHitSamples(now);
        RunReport report = new RunReport(usage, dispatches, decisions, rollup, guardrails, samples, reportOnly);
        log.info("retention {}: usage_events={} provider_dispatches={} decision_log={} budget_rollup={} "
                        + "guardrail_events={} cache_hit_samples={} (usage_events_days={} tenant_default_days={} "
                        + "decision_log_cap_days={} guardrail_days=compliance:{}/flag:{}/degraded:{} "
                        + "cache_samples_days={})",
                reportOnly ? "report-only (nothing deleted)" : "purged",
                usage, dispatches, decisions, rollup, guardrails, samples, usageEventsDays, tenantDefaultDays,
                decisionLogCapDays, guardrailComplianceDays, guardrailFlagDays, guardrailDegradedDays,
                cacheSamplesDays);
        return report;
    }

    // ── guardrail_events: per-action, operator-only (retention-c) ────────────

    /**
     * Four predicates, no org loop (operator-only by ruling — see the class Javadoc): the three
     * durability classes plus the catch-all that keeps unknown/future action values from becoming
     * silently immortal. Each rides {@code idx_guardrail_events_occurred} (the settled index
     * finding) through the same batched/idempotent machinery as every other table.
     */
    private long purgeGuardrailEvents(Instant now) {
        long total = 0;
        total += apply("guardrail_events",
                "from guardrail_events where action in (" + COMPLIANCE_ACTIONS + ") and occurred_at < ?",
                new Object[]{ts(now, guardrailComplianceDays)});
        total += apply("guardrail_events",
                "from guardrail_events where action = 'flag' and occurred_at < ?",
                new Object[]{ts(now, guardrailFlagDays)});
        total += apply("guardrail_events",
                "from guardrail_events where action = 'degraded' and occurred_at < ?",
                new Object[]{ts(now, guardrailDegradedDays)});
        // the catch-all: an action value this class has never heard of is still bounded —
        // at the compliance window, the most conservative bounded choice
        total += apply("guardrail_events",
                "from guardrail_events where action not in (" + ALL_KNOWN_ACTIONS + ") and occurred_at < ?",
                new Object[]{ts(now, guardrailComplianceDays)});
        return total;
    }

    // ── usage_events: the operator-only billing knob ─────────────────────────

    private long purgeUsageEvents(Instant now, boolean manifest) {
        Timestamp cutoff = ts(now, usageEventsDays);
        if (!manifest) {
            retained("usage_events", 0);
            return apply("usage_events", "from usage_events where created_at < ?", new Object[]{cutoff});
        }
        retained("usage_events", countRetained("from usage_events ue where ue.created_at < ? and " + unresolvedReservationOf("ue"), cutoff));
        return apply("usage_events", "from usage_events ue where ue.created_at < ? and not " + unresolvedReservationOf("ue"),
                new Object[]{cutoff});
    }

    /**
     * R2 (7 Oct 2026; prompt 34 B1, review 35). A reservation that is still unresolved - any counter_reservation row NOT
     * in ManifestRetention's terminal whitelist, which ManifestRetention itself never deletes - is kept "until a
     * recovery that derives its balances from the charges includes it, or an operator resolves it with the evidence in
     * hand" (BudgetAttestationService). The usage row and its provider_dispatches rows ARE that evidence (the observe API
     * reaches dispatches only through the usage row), so the billing-window purge must not remove them while the
     * reservation is unresolved. Narrow by construction: only requests with a non-terminal reservation are kept; every
     * other row purges by age exactly as before; no new horizon. {@code not coalesce(..., false)}: a state not
     * demonstrably terminal (including NULL apply_state) protects. The protection sits INSIDE the batch sub-select, so
     * protected rows are never picked and the delete loop still ends on its first short batch.
     */
    private static String unresolvedReservationOf(String alias) {
        return "exists (select 1 from counter_reservation cr where cr.request_id = " + alias + ".request_id and not coalesce("
                + ManifestRetention.ELIGIBLE + ", false))";
    }

    /** counter_reservation is runtime DDL (ReservationManifest, manifest flag). Absent -> no reservation can be
     *  unresolved, and the purge keeps its original predicate (a missing table must never stop the billing purge).
     *  Not gated on the manifest FLAG: a deployment that turned the manifest off can still hold unresolved rows. */
    private boolean reservationManifestPresent() {
        Integer n = jdbc.queryForObject("select count(*) from information_schema.tables where lower(table_name) = "
                + "'counter_reservation' and lower(table_schema) = lower(current_schema())", Integer.class);
        return n != null && n > 0;
    }

    private long countRetained(String fromWhere, Timestamp cutoff) {
        Long n = jdbc.queryForObject("select count(*) " + fromWhere, Long.class, cutoff);
        return n == null ? 0 : n;
    }

    private final java.util.concurrent.ConcurrentMap<String, java.util.concurrent.atomic.AtomicLong> retainedUnresolved =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** gateway.retention.retained_unresolved{table}: rows past the billing window kept ONLY because their request still
     *  has an unresolved reservation - the growth an operator must see (set every run, report-only included). */
    private void retained(String table, long n) {
        retainedUnresolved.computeIfAbsent(table, t -> {
            java.util.concurrent.atomic.AtomicLong v = new java.util.concurrent.atomic.AtomicLong();
            Gauge.builder("gateway.retention.retained_unresolved", v, java.util.concurrent.atomic.AtomicLong::get)
                    .description("Rows past the billing retention window kept because their request has an unresolved reservation")
                    .tag("table", t).register(meters);
            return v;
        }).set(n);
    }

    /** Test seam: the last-run retained count per table. */
    long retainedUnresolved(String table) {
        java.util.concurrent.atomic.AtomicLong v = retainedUnresolved.get(table);
        return v == null ? -1 : v.get();
    }

    /**
     * provider_dispatches (V52) is billing evidence for the same requests usage_events records - one
     * row per physical provider send - so it follows the same operator-only knob, never a tenant's.
     * Keeping it longer would be storage for evidence of rows already gone; keeping it shorter would
     * leave request rows whose sends can no longer be reconciled.
     */
    private long purgeProviderDispatches(Instant now, boolean manifest) {
        Timestamp cutoff = ts(now, usageEventsDays);
        if (!manifest) {
            retained("provider_dispatches", 0);
            return apply("provider_dispatches", "from provider_dispatches where dispatched_at < ?", new Object[]{cutoff});
        }
        retained("provider_dispatches", countRetained("from provider_dispatches pd where pd.dispatched_at < ? and "
                + unresolvedReservationOf("pd"), cutoff));
        return apply("provider_dispatches", "from provider_dispatches pd where pd.dispatched_at < ? and not "
                + unresolvedReservationOf("pd"), new Object[]{cutoff});
    }

    /** One org's retention row, read natively (no JPA session in a maintenance job; also keeps the
     *  retention package free of an identity-package dependency — identity depends on THIS package
     *  for the floor constant, and a cycle would be the architecture lying about its layering). */
    private record OrgRetention(UUID id, Integer days) { }

    private List<OrgRetention> allOrgs() {
        return jdbc.query("select id, retention_days from organizations",
                (rs, i) -> new OrgRetention(rs.getObject("id", UUID.class),
                        rs.getObject("retention_days", Integer.class)));
    }

    // ── decision_log: per-tenant, capped by the operator decision-log knob ───

    private long purgeDecisionLog(Instant now) {
        long total = 0;
        List<OrgRetention> all = allOrgs();
        for (OrgRetention org : all) {
            int effective = capDecisionLog(daysFor(org));
            total += apply("decision_log",
                    "from decision_log where tenant = ? and ts < ?",
                    new Object[]{org.id().toString(), ts(now, effective)});
        }
        // Rows owned by no known org (null-tenant static-strategy rows, orgs since deleted) are
        // operator-scope: gateway default, capped like any tenant. With zero known orgs EVERY row is
        // unknown, so the tenant restriction disappears entirely (an "not in ()" that silently matched
        // nothing would make ghost rows immortal — caught by the unknown-org pin).
        Timestamp cutoff = ts(now, capDecisionLog(tenantDefaultDays));
        StringBuilder where = new StringBuilder("from decision_log where ts < ?");
        List<Object> args = new ArrayList<>();
        args.add(cutoff);
        if (!all.isEmpty()) {
            where.append(" and (tenant is null or tenant not in (")
                    .append(placeholders(all.size())).append("))");
            all.forEach(o -> args.add(o.id().toString()));
        }
        total += apply("decision_log", where.toString(), args.toArray());
        return total;
    }

    /** The ruled cap interaction: effective = min(tenant value, operator cap); cap ≤ 0 = uncapped. */
    private int capDecisionLog(int tenantDays) {
        return decisionLogCapDays > 0 ? Math.min(tenantDays, decisionLogCapDays) : tenantDays;
    }

    // ── budget_rollup: per-tenant, uncapped, live-period-guarded ─────────────

    private long purgeBudgetRollup(Instant now) {
        // The SAME window definition as the sweep and the reader (M-WINDOW-CONSISTENT): the guard must
        // protect exactly the window the sweep is writing, not a near-miss recomputation of it.
        Timestamp currentWindowStart =
                Timestamp.from(Instant.ofEpochMilli((now.toEpochMilli() / windowMillis) * windowMillis));
        long total = 0;
        List<OrgRetention> all = allOrgs();
        for (OrgRetention org : all) {
            // window_start < currentWindowStart is the LIVE-PERIOD GUARD — a short retention plus an
            // old-enough window boundary makes cutoff > currentWindowStart genuinely reachable, and
            // without the guard the purge would eat the row the sweep is actively rebuilding.
            total += apply("budget_rollup",
                    "from budget_rollup where org_id = ? and window_start < ? and window_start < ?",
                    new Object[]{org.id(), ts(now, daysFor(org)), currentWindowStart});
        }
        // Same unknown-org rule as decision_log — and the live-period guard applies here too.
        Timestamp cutoff = ts(now, tenantDefaultDays);
        StringBuilder where = new StringBuilder(
                "from budget_rollup where window_start < ? and window_start < ?");
        List<Object> args = new ArrayList<>();
        args.add(cutoff);
        args.add(currentWindowStart);
        if (!all.isEmpty()) {
            where.append(" and (org_id is null or org_id not in (")
                    .append(placeholders(all.size())).append("))");
            all.forEach(o -> args.add(o.id()));
        }
        total += apply("budget_rollup", where.toString(), args.toArray());
        return total;
    }

    // ── shared mechanics ─────────────────────────────────────────────────────

    private int daysFor(OrgRetention org) {
        return org.days() != null ? org.days() : tenantDefaultDays;
    }

    /** {@code ?, ?, …} for a parameterized IN list (org counts are small — the top of the hierarchy). */
    private static String placeholders(int n) {
        return String.join(", ", java.util.Collections.nCopies(n, "?"));
    }

    private Timestamp ts(Instant now, int days) {
        return Timestamp.from(now.minus(Duration.ofDays(days)));
    }

    /** Report-only counts; otherwise batched-deletes until the predicate is empty. */
    // -- cache_hit_samples: the fifth table (launch-board retention close-out) ----------------

    /**
     * Debug samples age out at {@code pointsman.retention.cache-samples-days} (default 30, operator-only):
     * they exist for offline grading of recent hits, no read surface promises a longer window, and
     * under {@code pointsman.cache.debug-sample-content=true} they carry customer text - the startup
     * announcer's "the nightly purge bounds retention" is a promise THIS method keeps. Rides
     * {@code idx_cache_hit_samples_occurred}.
     *
     * <p>The one growing table deliberately NOT here: {@code admin_audit_events}. RULED retained
     * indefinitely - an audit trail that silently self-deletes is worse than growth bounded by
     * config-change frequency (rows arrive per admin action, not per request). Revisit only with a
     * compliance requirement in hand.
     */
    private long purgeCacheHitSamples(Instant now) {
        return apply("cache_hit_samples",
                "from cache_hit_samples where occurred_at < ?",
                new Object[]{ts(now, cacheSamplesDays)});
    }

    private long apply(String table, String fromWhere, Object[] args) {
        if (reportOnly) {
            Long n = jdbc.queryForObject("select count(*) " + fromWhere, Long.class, args);
            return n == null ? 0 : n;
        }
        return batchedDelete(table, fromWhere, args);
    }

    /**
     * Loop of bounded deletes, each its own short transaction (JdbcTemplate autocommit — a purge must
     * never hold a long transaction against the hot path's tables). Portable across H2 and Postgres:
     * id-keyed tables sub-select ids; budget_rollup (composite PK, no id) sub-selects the PK triple
     * with a row-value {@code IN}.
     */
    private long batchedDelete(String table, String fromWhere, Object[] args) {
        String delete = "budget_rollup".equals(table)
                ? "delete from budget_rollup where (entity_type, entity_id, window_start) in "
                        + "(select entity_type, entity_id, window_start " + fromWhere + " limit ?)"
                : "delete from " + table + " where id in (select id " + fromWhere + " limit ?)";
        Object[] withLimit = new Object[args.length + 1];
        System.arraycopy(args, 0, withLimit, 0, args.length);
        withLimit[args.length] = batchSize;

        long total = 0;
        int deleted;
        do {
            deleted = jdbc.update(delete, withLimit);
            total += deleted;
        } while (deleted == batchSize);
        if (total > 0) {
            Counter.builder("gateway.retention.purged_rows")
                    .description("Rows removed by the nightly retention purge")
                    .tag("table", table)
                    .register(meters)
                    .increment(total);
        }
        return total;
    }
}
