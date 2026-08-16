package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.api.admin.AnalyticsQueryService.Bucket;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.api.admin.AnalyticsQueryService.CacheStats;
import dev.pointsman.gateway.api.admin.AnalyticsQueryService.ErrorCount;
import dev.pointsman.gateway.api.admin.AnalyticsQueryService.GroupRow;
import dev.pointsman.gateway.api.admin.AnalyticsQueryService.Totals;
import dev.pointsman.gateway.tenancy.ControlPlaneAuthz;
import dev.pointsman.gateway.tenancy.Role;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

/**
 * {@code /admin/observe/analytics/*} — Phase B: the ledger-backed analytics dashboard's data
 * plane. The TENANT-visible counterpart to the ADMIN-only metrics Overview: the ledger is
 * org-labeled, so scoping is VERBATIM P4a — ADMIN reads any {@code ?org=}; TENANT_ADMIN and
 * VIEWER are locked to their own (403 on foreign). Works on every install: Postgres only, no
 * observability backend required. Aggregation is server-side ONLY — raw rows never leave for
 * chart data.
 */
@RestController
@RequestMapping("/admin/observe/analytics")
public class ObserveAnalyticsController {

    private static final String GATE = "observe.analytics";

    private final AnalyticsQueryService analytics;
    private final ControlPlaneAuthz authz;

    public ObserveAnalyticsController(AnalyticsQueryService analytics, ControlPlaneAuthz authz) {
        this.analytics = analytics;
        this.authz = authz;
    }

    /** {@code window}: 24h | 7d | 30d (default 24h). Bucket unit is server-chosen. */
    private record Window(Instant from, String unit, int hours) {
        static Window of(String window) {
            int hours = switch (window == null ? "24h" : window) {
                case "7d" -> 7 * 24;
                case "30d" -> 30 * 24;
                default -> 24;
            };
            return new Window(Instant.now().minus(hours, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS),
                    AnalyticsQueryService.bucketUnit(hours), hours);
        }
    }

    @GetMapping("/overview")
    public OverviewResponse overview(@RequestParam UUID org,
                                     @RequestParam(required = false) String window) {
        authz.requireAtLeast(GATE, TargetKind.ORG, org, dev.pointsman.gateway.core.grant.Role.VIEWER,
                authz.oldOwnOrgRule(org, Role.TENANT_ADMIN, Role.VIEWER));
        Window w = Window.of(window);
        Totals t = analytics.totals(org, w.from());
        // B.1: the SAME-length window immediately before — the Stripe-card deltas' baseline.
        // The frontend renders NO delta when the prior window is empty (honest absence).
        Instant priorFrom = w.from().minus(w.hours(), ChronoUnit.HOURS);
        Totals p = analytics.totals(org, priorFrom, w.from());
        return new OverviewResponse(w.hours(), w.unit(),
                analytics.overviewSeries(org, w.from(), w.unit()).stream().map(SeriesPoint::from).toList(),
                toDto(t), p.requests() == 0 ? null : toDto(p));
    }

    private static TotalsDto toDto(Totals t) {
        return new TotalsDto(t.requests(), t.failures(),
                t.requests() == 0 ? null : (1 - (double) t.failures() / t.requests()) * 100,
                t.spend(), t.tokens(), t.meanLatencyMs(), t.p95LatencyMs());
    }

    @GetMapping("/groupby")
    public List<GroupRowDto> groupBy(@RequestParam UUID org,
                                     @RequestParam(required = false) String window,
                                     @RequestParam(defaultValue = "model") String dimension) {
        authz.requireAtLeast(GATE, TargetKind.ORG, org, dev.pointsman.gateway.core.grant.Role.VIEWER,
                authz.oldOwnOrgRule(org, Role.TENANT_ADMIN, Role.VIEWER));
        Window w = Window.of(window);
        var sparks = analytics.groupSparklines(org, w.from(), w.unit(), dimension);
        return analytics.groupBy(org, w.from(), dimension).stream()
                .map(r -> GroupRowDto.from(r, sparks.get(r.value())))
                .toList();
    }

    @GetMapping("/cache")
    public CacheResponse cache(@RequestParam UUID org,
                               @RequestParam(required = false) String window) {
        authz.requireAtLeast(GATE, TargetKind.ORG, org, dev.pointsman.gateway.core.grant.Role.VIEWER,
                authz.oldOwnOrgRule(org, Role.TENANT_ADMIN, Role.VIEWER));
        Window w = Window.of(window);
        CacheStats c = analytics.cache(org, w.from(), w.unit());
        long total = c.hits() + c.misses();
        return new CacheResponse(
                c.hits(), c.misses(),
                total == 0 ? null : (double) c.hits() / total * 100,
                c.hitMeanLatencyMs(), c.missMeanLatencyMs(),
                c.hitSeries().stream().map(b -> new CachePoint(b.t().getEpochSecond(),
                        b.requests(), b.failures())).toList(),
                c.savedEstimateUsd());
    }

    @GetMapping("/errors")
    public ErrorsResponse errors(@RequestParam UUID org,
                                 @RequestParam(required = false) String window) {
        authz.requireAtLeast(GATE, TargetKind.ORG, org, dev.pointsman.gateway.core.grant.Role.VIEWER,
                authz.oldOwnOrgRule(org, Role.TENANT_ADMIN, Role.VIEWER));
        Window w = Window.of(window);
        List<SeriesPoint> series = analytics.overviewSeries(org, w.from(), w.unit())
                .stream().map(SeriesPoint::from).toList();
        return new ErrorsResponse(series,
                analytics.errorsByType(org, w.from()).stream().map(ErrorCountDto::from).toList(),
                analytics.errorsByStatus(org, w.from()).stream().map(ErrorCountDto::from).toList(),
                analytics.errorsByModel(org, w.from()).stream().map(ErrorCountDto::from).toList());
    }

    // ── shaped DTOs (snake_case) ───────────────────────────────────────────────

    public record SeriesPoint(long t, long requests, long failures, BigDecimal spend, long tokens,
                              @JsonProperty("prompt_tokens") long promptTokens,
                              @JsonProperty("completion_tokens") long completionTokens,
                              /** null when the bucket has no measured latency (pre-V14) — a gap, not 0. */
                              @JsonProperty("mean_latency_ms") Double meanLatencyMs,
                              @JsonProperty("p50_latency_ms") Double p50LatencyMs,
                              @JsonProperty("p95_latency_ms") Double p95LatencyMs) {
        static SeriesPoint from(Bucket b) {
            return new SeriesPoint(b.t().getEpochSecond(), b.requests(), b.failures(), b.spend(), b.tokens(),
                    b.promptTokens(), b.completionTokens(),
                    b.meanLatencyMs(), b.p50LatencyMs(), b.p95LatencyMs());
        }
    }

    public record TotalsDto(long requests, long failures,
                            @JsonProperty("success_rate_pct") Double successRatePct,
                            BigDecimal spend, long tokens,
                            @JsonProperty("mean_latency_ms") Double meanLatencyMs,
                            @JsonProperty("p95_latency_ms") Double p95LatencyMs) { }

    public record OverviewResponse(@JsonProperty("window_hours") int windowHours,
                                   @JsonProperty("bucket_unit") String bucketUnit,
                                   List<SeriesPoint> series, TotalsDto totals,
                                   /** null when the prior window had no traffic — no delta shown. */
                                   @JsonProperty("prior_totals") TotalsDto priorTotals) { }

    public record GroupRowDto(String value, long requests, long failures,
                              @JsonProperty("success_rate_pct") Double successRatePct,
                              @JsonProperty("prompt_tokens") long promptTokens,
                              @JsonProperty("completion_tokens") long completionTokens,
                              BigDecimal cost,
                              @JsonProperty("avg_tokens") Double avgTokens,
                              @JsonProperty("mean_latency_ms") Double meanLatencyMs,
                              @JsonProperty("p95_latency_ms") Double p95LatencyMs,
                              @JsonProperty("last_seen") Instant lastSeen,
                              /** per-group request trend for the inline sparkline (t, v pairs). */
                              List<long[]> spark) {
        static GroupRowDto from(GroupRow r, List<long[]> spark) {
            return new GroupRowDto(r.value(), r.requests(), r.failures(),
                    r.requests() == 0 ? null : (1 - (double) r.failures() / r.requests()) * 100,
                    r.promptTokens(), r.completionTokens(), r.cost(), r.avgTokens(),
                    r.meanLatencyMs(), r.p95LatencyMs(), r.lastSeen(),
                    spark == null ? List.of() : spark);
        }
    }

    public record CachePoint(long t, long hits, long misses) { }

    public record CacheResponse(long hits, long misses,
                                @JsonProperty("hit_rate_pct") Double hitRatePct,
                                @JsonProperty("hit_mean_latency_ms") Double hitMeanLatencyMs,
                                @JsonProperty("miss_mean_latency_ms") Double missMeanLatencyMs,
                                List<CachePoint> series,
                                @JsonProperty("saved_estimate_usd") BigDecimal savedEstimateUsd) { }

    public record ErrorCountDto(String key, long count) {
        static ErrorCountDto from(ErrorCount e) {
            return new ErrorCountDto(e.key(), e.count());
        }
    }

    public record ErrorsResponse(List<SeriesPoint> series,
                                 @JsonProperty("by_type") List<ErrorCountDto> byType,
                                 @JsonProperty("by_status") List<ErrorCountDto> byStatus,
                                 @JsonProperty("by_model") List<ErrorCountDto> byModel) { }
}
