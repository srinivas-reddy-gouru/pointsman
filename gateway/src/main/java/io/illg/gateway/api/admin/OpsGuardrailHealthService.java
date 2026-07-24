package io.illg.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.illg.gateway.guardrail.ExternalGuardrail;
import io.illg.gateway.guardrail.Guardrail;
import io.illg.gateway.guardrail.GuardrailEvent;
import io.illg.gateway.guardrail.GuardrailEventRepository;
import io.illg.gateway.guardrail.GuardrailMode;
import io.illg.gateway.guardrail.Stage;
import io.illg.gateway.guardrail.detect.PiiEngine;
import io.illg.gateway.guardrail.detect.PresidioEngine;
import io.illg.gateway.guardrail.settings.GuardrailResolver;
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

    private final List<Guardrail> guardrails;
    private final GuardrailResolver resolver;
    private final GuardrailEventRepository events;
    private final MeterRegistry meters;
    private final ObjectProvider<PiiEngine> piiEngine;

    public OpsGuardrailHealthService(List<Guardrail> guardrails,
                                     GuardrailResolver resolver,
                                     GuardrailEventRepository events,
                                     MeterRegistry meters,
                                     ObjectProvider<PiiEngine> piiEngine) {
        this.guardrails = guardrails;
        this.resolver = resolver;
        this.events = events;
        this.meters = meters;
        this.piiEngine = piiEngine;
    }

    public HealthResponse health(int windowHours) {
        int bucketHours = windowHours <= THREE_HOUR_AT_OR_BELOW_HOURS ? 3 : 24;
        int bucketCount = (windowHours + bucketHours - 1) / bucketHours;
        Instant since = Instant.now().minus(windowHours, ChronoUnit.HOURS);

        List<GuardrailEvent> degraded = events.findByActionAndOccurredAtGreaterThanEqual("degraded", since);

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
            long open = 0;
            long closed = 0;
            long viaMonitor = 0;
            long viaOverride = 0;
            long[] bucketOpen = new long[bucketCount];
            long[] bucketClosed = new long[bucketCount];
            for (GuardrailEvent e : degraded) {
                if (!g.name().equals(e.getGuardrailName())) {
                    continue;
                }
                String failed = detail(e, "failed");
                String via = detail(e, "via");
                int idx = bucketIndex(since, e.getOccurredAt(), bucketHours, bucketCount);
                if ("open".equals(failed)) {
                    open++;
                    bucketOpen[idx]++;
                    if ("monitor".equals(via)) {
                        viaMonitor++;
                    } else if ("override".equals(via)) {
                        viaOverride++;
                    }
                } else if ("closed".equals(failed)) {
                    closed++;
                    bucketClosed[idx]++;
                }
                // an unrecognized direction is never counted into either side — no fabrication
            }
            eventsOpen += open;
            eventsClosed += closed;
            List<BucketCount> buckets = new ArrayList<>(bucketCount);
            for (int i = 0; i < bucketCount; i++) {
                buckets.add(new BucketCount(since.plus((long) i * bucketHours, ChronoUnit.HOURS),
                        bucketOpen[i], bucketClosed[i]));
            }
            rules.add(new RuleHealth(g.name(), stagesOf(g), enabled,
                    mode.name().toLowerCase(java.util.Locale.ROOT), external,
                    resolver.failOpenOnError(g.name()),
                    new Degradations(open, closed, viaMonitor, viaOverride), buckets));
        }

        return new HealthResponse(windowHours, bucketHours,
                new ScopeNotes(
                        "cluster-wide — audit-backed rows, exact (sampling-exempt), not sampled",
                        "this-instance — process-local metrics registry"),
                rules, latencyRows(presidioActive),
                new Summary(enabledCount, enforceCount, monitorCount, externalCount,
                        eventsOpen, eventsClosed));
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

    private static int bucketIndex(Instant since, Instant at, int bucketHours, int bucketCount) {
        long hoursIn = ChronoUnit.HOURS.between(since, at);
        int idx = (int) (hoursIn / bucketHours);
        return Math.min(Math.max(idx, 0), bucketCount - 1);
    }

    private static String detail(GuardrailEvent e, String key) {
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
            Summary summary) { }

    /** The two-scopes honesty labels, carried ON the wire so the FE renders them. */
    public record ScopeNotes(String counts, String latency) { }

    public record RuleHealth(
            String name,
            List<String> stages,
            boolean enabled,
            String mode,
            boolean external,
            @JsonProperty("fail_open_on_error") boolean failOpenOnError,
            Degradations degradations,
            List<BucketCount> buckets) { }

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
