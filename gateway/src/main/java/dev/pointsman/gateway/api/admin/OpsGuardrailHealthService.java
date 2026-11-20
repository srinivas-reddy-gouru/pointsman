package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.guardrail.ExternalGuardrail;
import dev.pointsman.gateway.guardrail.Guardrail;
import dev.pointsman.gateway.guardrail.GuardrailEventRepository;
import dev.pointsman.gateway.guardrail.GuardrailMode;
import dev.pointsman.gateway.guardrail.Stage;
import dev.pointsman.gateway.guardrail.detect.PiiEngine;
import dev.pointsman.gateway.guardrail.detect.PresidioEngine;
import dev.pointsman.gateway.guardrail.settings.GuardrailResolver;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.ValueAtPercentile;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * GR-7 — the aggregate behind {@code GET /admin/ops/guardrails/health}: degraded-mode visibility
 * over a requested window. Reads the existing surfaces, reshapes nothing: per-rule effective
 * enabled/mode from the P5b/P5c resolver (global-effective — this is the operator's page), the
 * {@code fail_open_on_error} override state, degradation rows from {@code guardrail_events}
 * (written sampling-exempt at the GR-1 site — the counts here are exact by construction), and
 * p50/p99 from the shared external-latency timer beside each rule's LIVE {@code timeout-ms}.
 *
 * <h2>Two scopes on one page — labeled, never blurred</h2>
 * <p>Counts are CLUSTER-WIDE (database rows: every instance's degradations land in one table).
 * Latency percentiles are THIS-INSTANCE (the process-local meter registry). The response carries
 * both labels so the FE renders the caveat instead of implying one scope; see {@code scopes}.
 *
 * <h2>Never pre-summed</h2>
 * <p>Failed-open (traffic proceeded UNCHECKED) and failed-closed (requests blocked by
 * {@code guardrail_unavailable}) are different incidents — the wire carries them as separate
 * fields at every level and offers no total, so a summed "degradations: N" cannot be read off
 * this response without the FE committing the sin itself.
 *
 * <h2>Query shape</h2>
 * <p>One indexed range fetch of the window's {@code action='degraded'} rows with the failed/via
 * split done in Java — not JSON-extraction SQL (the H2-vs-PG divergence trap). Degradations are
 * rare by construction, so the window fetch is O(few); no rollup, no probe (declared).
 */
@Service
public class OpsGuardrailHealthService {

    private static final String TIMER = "gateway.guardrail.external.duration";
    /** Windows ≤ 2 days bucket at 3h (the prototype's sparkline grain); longer windows daily. */
    private static final int THREE_HOUR_AT_OR_BELOW_HOURS = 48;

    /** UX-1: how many top contributing orgs the flag attribution carries. */
    private static final int ATTRIBUTION_TOP_N = 3;

    private final List<Guardrail> guardrails;
    private final GuardrailResolver resolver;
    private final GuardrailEventRepository events;
    private final MeterRegistry meters;
    private final ObjectProvider<PiiEngine> piiEngine;
    /** UX-1: the configured audit sample rate — block/flag/redact rows ride it (degradations do
     *  NOT: they're sampling-exempt), so the activity counts' exactness is CONDITIONAL and the
     *  response says so ({@code exact} = rate == 1.0; the P6a disclosure pattern). */
    private final double auditSampleRate;

    public OpsGuardrailHealthService(List<Guardrail> guardrails,
                                     GuardrailResolver resolver,
                                     GuardrailEventRepository events,
                                     MeterRegistry meters,
                                     ObjectProvider<PiiEngine> piiEngine,
                                     @org.springframework.beans.factory.annotation.Value(
                                             "${pointsman.guardrails.audit-sample-rate:1.0}") double auditSampleRate) {
        this.guardrails = guardrails;
        this.resolver = resolver;
        this.events = events;
        this.meters = meters;
        this.piiEngine = piiEngine;
        this.auditSampleRate = auditSampleRate;
    }

    @org.springframework.transaction.annotation.Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public HealthResponse health(int windowHours) {
        int bucketHours = windowHours <= THREE_HOUR_AT_OR_BELOW_HOURS ? 3 : 24;
        int bucketCount = (windowHours + bucketHours - 1) / bucketHours;
        Instant until = Instant.now();
        Instant since = until.minus(windowHours, ChronoUnit.HOURS);
        // Fold bounded metadata pages directly into fixed configured-rule/bucket counters.
        Map<String, DegradedCounts> degraded = new LinkedHashMap<>();
        guardrails.forEach(g -> degraded.put(g.name(), new DegradedCounts(bucketCount)));
        int eventPage = 0;
        boolean more;
        do {
            var rows = events.degradationPage(since, until, guardrails.stream().map(Guardrail::name).toList(), org.springframework.data.domain.PageRequest.of(eventPage++, 500));
            for (var e : rows) {
                var counts = degraded.get(e.getGuardrailName());
                if (counts == null) continue;
                int idx = bucketIndex(since, e.getOccurredAt(), bucketHours, bucketCount);
                String failed = detail(e, "failed"), via = detail(e, "via");
                if ("open".equals(failed)) {
                    counts.open[idx]++;
                    if ("monitor".equals(via)) counts.monitor++; else if ("override".equals(via)) counts.override++;
                } else if ("closed".equals(failed)) counts.closed[idx]++;
            }
            more = rows.hasNext();
        } while (more);

        // UX-1: activity via GROUP BY push-downs over real columns (action/stage/tenant_id) —
        // fires are not rare the way degradations are, so O(groups) beats O(rows); and with no
        // JSON in the predicates there is no H2-vs-PG divergence to dodge.
        Map<String, Activity> activityByRule = activity(since);
        Map<String, List<OrgCount>> attributionByRule = attribution(since);
        Map<String, Instant> earliestFlagByRule = new LinkedHashMap<>();
        for (Object[] row : events.earliestFlagByRule(since,guardrails.stream().map(Guardrail::name).toList())) {
            earliestFlagByRule.put((String) row[0], (Instant) row[1]);
        }

        boolean presidioActive = piiEngine.getIfAvailable() instanceof PresidioEngine;
        List<Guardrail> ordered = guardrails.stream()
                .sorted(Comparator
                        .comparing((Guardrail g) -> g.stages().contains(Stage.INPUT) ? 0 : 1)
                        .thenComparingInt(Guardrail::order))
                .toList();

        List<RuleHealth> rules = new ArrayList<>();
        long eventsOpen = 0;
        long eventsClosed = 0;
        int enabledCount = 0;
        int enforceCount = 0;
        int monitorCount = 0;
        int externalCount = 0;
        for (Guardrail g : ordered) {
            boolean enabled = resolver.effectiveEnabled(g, g.enabled(), null);
            GuardrailMode mode = resolver.effectiveMode(g, g.mode(), null);
            boolean external = isExternal(g, presidioActive);
            if (enabled) {
                enabledCount++;
                if (mode == GuardrailMode.ENFORCE) {
                    enforceCount++;
                } else {
                    monitorCount++;
                }
                if (external) {
                    externalCount++;
                }
            }
            var counts = degraded.get(g.name());
            long[] bucketOpen = counts.open, bucketClosed = counts.closed;
            long open = java.util.Arrays.stream(bucketOpen).sum(), closed = java.util.Arrays.stream(bucketClosed).sum();
            long viaMonitor = counts.monitor, viaOverride = counts.override;
            eventsOpen += open;
            eventsClosed += closed;
            List<BucketCount> buckets = new ArrayList<>(bucketCount);
            for (int i = 0; i < bucketCount; i++) {
                buckets.add(new BucketCount(since.plus((long) i * bucketHours, ChronoUnit.HOURS),
                        bucketOpen[i], bucketClosed[i]));
            }
            rules.add(new RuleHealth(g.name(), stagesOf(g), g.order(), enabled,
                    mode.name().toLowerCase(java.util.Locale.ROOT), external,
                    resolver.failOpenOnError(g.name()),
                    new Degradations(open, closed, viaMonitor, viaOverride), buckets,
                    activityByRule.getOrDefault(g.name(), Activity.NONE),
                    attributionByRule.getOrDefault(g.name(), List.of()),
                    earliestFlagByRule.get(g.name())));
        }

        return new HealthResponse(windowHours, bucketHours,
                new ScopeNotes(
                        "cluster-wide — audit-backed rows, exact (sampling-exempt), not sampled",
                        "this-instance — process-local metrics registry"),
                rules, latencyRows(presidioActive),
                new Summary(enabledCount, enforceCount, monitorCount, externalCount,
                        eventsOpen, eventsClosed),
                auditSampleRate, auditSampleRate >= 1.0);
    }

    /** UX-1: per-rule per-action per-stage counts — never merged across actions or stages. */
    private Map<String, Activity> activity(Instant since) {
        Map<String, long[]> raw = new LinkedHashMap<>();   // [blockIn, blockOut, flagIn, flagOut, redactIn, redactOut]
        for (Object[] row : events.countByRuleActionStage(List.of("block", "flag", "redact"), since,guardrails.stream().map(Guardrail::name).toList())) {
            long[] slots = raw.computeIfAbsent((String) row[0], k -> new long[6]);
            int actionBase = switch ((String) row[1]) {
                case "block" -> 0;
                case "flag" -> 2;
                default -> 4;
            };
            int idx = actionBase + ("output".equals(row[2]) ? 1 : 0);
            slots[idx] += ((Number) row[3]).longValue();
        }
        Map<String, Activity> out = new LinkedHashMap<>();
        raw.forEach((rule, s) -> out.put(rule, new Activity(
                new ActionStageCounts(s[0], s[1]),
                new ActionStageCounts(s[2], s[3]),
                new ActionStageCounts(s[4], s[5]))));
        return out;
    }

    /** UX-1 (ruling B): the top contributing orgs per rule's flags — attribution, never judgment. */
    private Map<String, List<OrgCount>> attribution(Instant since) {
        Map<String, List<OrgCount>> byRule = new LinkedHashMap<>();
        for (Object[] row : events.flagCountsByRuleAndTenant(since,guardrails.stream().map(Guardrail::name).toList())) {
            byRule.computeIfAbsent((String) row[0], k -> new ArrayList<>())
                    .add(new OrgCount((String) row[1], ((Number) row[2]).longValue()));
        }
        byRule.replaceAll((rule, list) -> list.stream()
                .sorted(Comparator.comparingLong(OrgCount::count).reversed())
                .limit(ATTRIBUTION_TOP_N).toList());
        return byRule;
    }

    /** External = makes a network call whose latency/outage can degrade the rule: the GR-4/GR-6
     *  {@link ExternalGuardrail} family, plus the PII rules when the Presidio engine is active. */
    private static boolean isExternal(Guardrail g, boolean presidioActive) {
        return g instanceof ExternalGuardrail
                || (presidioActive && ("pii".equals(g.name()) || "response-pii".equals(g.name())));
    }

    /** One row per external check name (= the timer's {@code name} tag vocabulary), each carrying
     *  the LIVE timeout budget; p50/p99 are null until this instance has made a call. */
    private List<LatencyRow> latencyRows(boolean presidioActive) {
        Map<String, Integer> budgets = new LinkedHashMap<>();
        for (Guardrail g : guardrails) {
            if (g instanceof ExternalGuardrail ext) {
                budgets.put(g.name(), ext.effectiveTimeoutMs());
            }
        }
        if (presidioActive && piiEngine.getIfAvailable() instanceof PresidioEngine presidio) {
            // the engine's timer rides the pii rule's name (SETTINGS_KEY) — same surface, one row
            budgets.put("pii", presidio.liveTimeoutMs());
        }
        List<LatencyRow> rows = new ArrayList<>();
        budgets.forEach((name, timeoutMs) -> {
            Timer timer = meters.find(TIMER).tag("name", name).timer();
            rows.add(new LatencyRow(name, percentileMs(timer, 0.5), percentileMs(timer, 0.99),
                    timeoutMs, "instance"));
        });
        return rows;
    }

    private static Double percentileMs(Timer timer, double percentile) {
        if (timer == null) {
            return null;
        }
        for (ValueAtPercentile v : timer.takeSnapshot().percentileValues()) {
            if (Math.abs(v.percentile() - percentile) < 1e-9) {
                return v.value(TimeUnit.MILLISECONDS);
            }
        }
        return null;
    }

    private static final class DegradedCounts {
        final long[] open, closed; long monitor, override;
        DegradedCounts(int buckets) { open = new long[buckets]; closed = new long[buckets]; }
    }

    private static int bucketIndex(Instant since, Instant at, int bucketHours, int bucketCount) {
        long hoursIn = ChronoUnit.HOURS.between(since, at);
        int idx = (int) (hoursIn / bucketHours);
        return Math.min(Math.max(idx, 0), bucketCount - 1);
    }

    private static String detail(dev.pointsman.gateway.guardrail.GuardrailEventRepository.Degradation e, String key) {
        Map<String, Object> d = e.getDetail();
        Object v = d == null ? null : d.get(key);
        return v == null ? null : String.valueOf(v);
    }

    private static List<String> stagesOf(Guardrail g) {
        List<String> stages = new ArrayList<>(2);
        if (g.stages().contains(Stage.INPUT)) {
            stages.add("input");
        }
        if (g.stages().contains(Stage.OUTPUT)) {
            stages.add("output");
        }
        return stages;
    }

    // ── wire shape (never-summed: open/closed stay separate fields at every level) ──────────

    public record HealthResponse(
            @JsonProperty("window_hours") int windowHours,
            @JsonProperty("bucket_hours") int bucketHours,
            ScopeNotes scopes,
            List<RuleHealth> rules,
            List<LatencyRow> latency,
            Summary summary,
            /** UX-1: activity rows ride audit-sample-rate (degradations do NOT); exactness is
             *  conditional and the FE's footer wording must key off {@code exact}. */
            @JsonProperty("audit_sample_rate") double auditSampleRate,
            boolean exact) { }

    /** The two-scopes honesty labels, carried ON the wire so the FE renders them. */
    public record ScopeNotes(String counts, String latency) { }

    public record RuleHealth(
            String name,
            List<String> stages,
            int order,
            boolean enabled,
            String mode,
            boolean external,
            @JsonProperty("fail_open_on_error") boolean failOpenOnError,
            Degradations degradations,
            List<BucketCount> buckets,
            Activity activity,
            @JsonProperty("flag_attribution") List<OrgCount> flagAttribution,
            @JsonProperty("earliest_flag") Instant earliestFlag) { }

    /** UX-1: per-action counts, split by stage — never merged across actions, never across stages. */
    public record Activity(ActionStageCounts block, ActionStageCounts flag, ActionStageCounts redact) {
        static final Activity NONE = new Activity(
                new ActionStageCounts(0, 0), new ActionStageCounts(0, 0), new ActionStageCounts(0, 0));
    }

    public record ActionStageCounts(long input, long output) { }

    /** UX-1 (ruling B): attribution — which org, how many. Judgment stays the operator's. */
    public record OrgCount(@JsonProperty("tenant_id") String tenantId, long count) { }

    /** The split, never a sum: open ≠ closed is the page's spine. via_* attributes the open side. */
    public record Degradations(
            @JsonProperty("failed_open") long failedOpen,
            @JsonProperty("failed_closed") long failedClosed,
            @JsonProperty("open_via_monitor") long openViaMonitor,
            @JsonProperty("open_via_override") long openViaOverride) { }

    public record BucketCount(
            Instant start,
            @JsonProperty("failed_open") long failedOpen,
            @JsonProperty("failed_closed") long failedClosed) { }

    public record LatencyRow(
            String name,
            @JsonProperty("p50_ms") Double p50Ms,
            @JsonProperty("p99_ms") Double p99Ms,
            @JsonProperty("timeout_ms") int timeoutMs,
            String scope) { }

    public record Summary(
            @JsonProperty("rules_enabled") int rulesEnabled,
            int enforce,
            int monitor,
            @JsonProperty("external_rules") int externalRules,
            @JsonProperty("events_open") long eventsOpen,
            @JsonProperty("events_closed") long eventsClosed) { }
}
