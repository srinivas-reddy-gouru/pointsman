package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.observability.PrometheusClient;
import dev.pointsman.gateway.observability.PrometheusClient.LabeledValue;
import dev.pointsman.gateway.observability.PrometheusClient.Point;
import dev.pointsman.gateway.tenancy.ControlPlaneAuthz;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * {@code /admin/observe/metrics/**} — the shaped metrics proxy (P4b, Option A).
 *
 * <p><b>ADMIN-only-global (RULED):</b> no metric carries a tenant label — the CardinalityGate
 * bounds labels to model/provider by design; per-request identity lives on spans. So these
 * series CANNOT be tenant-shaped, and this surface is the OPERATOR's global-health view. The
 * tenant's org-shaped view is the ledger-backed Requests page (P4a). Do not widen this gate
 * without adding real tenant labels first — a non-ADMIN reading global series is a
 * cross-tenant traffic-pattern leak.
 *
 * <p><b>Shaped, never passthrough:</b> the browser gets clean {t,v} series and named scalars —
 * no PromQL envelopes, no label soup. <b>Degradation is designed:</b> Prometheus absent (the
 * minimal compose, a dev box) → {@code available:false} with the reason, HTTP 200 — the page
 * renders the not-configured state, never a broken chart.
 */
@RestController
@RequestMapping("/admin/observe/metrics")
public class ObserveMetricsController {

    /** The /v1 data-plane URI whose RED signals the golden row shows. */
    private static final String V1 = "/v1/chat/completions";

    private final PrometheusClient prometheus;
    private final ControlPlaneAuthz authz;

    public ObserveMetricsController(PrometheusClient prometheus, ControlPlaneAuthz authz) {
        this.prometheus = prometheus;
        this.authz = authz;
    }

    /** The whole Overview in one shaped call: golden signals + the differentiator row. */
    @GetMapping("/overview")
    public OverviewResponse overview() {
        authz.requireAtLeast("observe.metrics", TargetKind.ROOT, null,
                dev.pointsman.gateway.core.grant.Role.ADMIN, authz.oldOperatorRule());
        Instant end = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        Instant start = end.minus(60, ChronoUnit.MINUTES);
        int step = 60;
        try {
            List<Point> rate = prometheus.queryRange(
                    "sum(rate(http_server_requests_seconds_count{uri=\"" + V1 + "\"}[5m])) * 60",
                    start, end, step);
            List<Point> p50 = latency(0.50, start, end, step);
            List<Point> p95 = latency(0.95, start, end, step);
            List<Point> p99 = latency(0.99, start, end, step);
            List<Point> errors = prometheus.queryRange(
                    "(sum(rate(http_server_requests_seconds_count{uri=\"" + V1 + "\",status=~\"5..\"}[5m])) or vector(0)) "
                            + "/ sum(rate(http_server_requests_seconds_count{uri=\"" + V1 + "\"}[5m])) * 100",
                    start, end, step);

            Double hits = prometheus.queryScalar("sum(gateway_cache_hits_total)");
            Double misses = prometheus.queryScalar("sum(gateway_cache_misses_total)");
            Double costSaved = prometheus.queryScalar("sum(gateway_cache_cost_saved_usd_total)");
            Double hitRate = hits == null || misses == null || hits + misses == 0
                    ? null : hits / (hits + misses) * 100;

            List<LabeledValue> spendByModel = prometheus.queryByLabel(
                    "sum by (model) (increase(gateway_request_cost_usd_total[60m]))", "model");
            double spendWindow = spendByModel.stream().mapToDouble(LabeledValue::v).sum();

            Double decisions = prometheus.queryScalar("sum(increase(gateway_bandit_decisions_total[60m]))");
            Double rewards = prometheus.queryScalar("sum(increase(gateway_bandit_rewards_delivered_total[60m]))");
            Double paramsAge = prometheus.queryScalar("max(gateway_bandit_params_age_seconds)");

            return new OverviewResponse(true, null, 60,
                    rate, new Latency(p50, p95, p99), errors,
                    new Cache(hitRate, n(hits), n(misses), costSaved),
                    new Spend(spendWindow, spendByModel.stream()
                            .map(l -> new ModelSpend(l.label(), l.v())).toList()),
                    new Bandit(n(decisions), n(rewards), paramsAge));
        } catch (PrometheusClient.PrometheusUnavailableException e) {
            // the DESIGNED absent state: HTTP 200, structured, honest about the enable path
            return OverviewResponse.unavailable(e.getMessage());
        }
    }

    private List<Point> latency(double q, Instant start, Instant end, int step) {
        return prometheus.queryRange(
                "histogram_quantile(" + q + ", sum(rate(http_server_requests_seconds_bucket{uri=\""
                        + V1 + "\"}[5m])) by (le)) * 1000",
                start, end, step);
    }

    private static long n(Double d) {
        return d == null ? 0L : Math.round(d);
    }

    // ── the shaped response (snake_case; clean {t,v} points, no PromQL envelopes) ──

    public record OverviewResponse(
            boolean available,
            String reason,
            @JsonProperty("window_minutes") int windowMinutes,
            @JsonProperty("request_rate_per_min") List<Point> requestRatePerMin,
            @JsonProperty("latency_ms") Latency latencyMs,
            @JsonProperty("error_rate_pct") List<Point> errorRatePct,
            Cache cache,
            Spend spend,
            Bandit bandit) {

        static OverviewResponse unavailable(String reason) {
            return new OverviewResponse(false, reason, 0, null, null, null, null, null, null);
        }
    }

    public record Latency(List<Point> p50, List<Point> p95, List<Point> p99) { }

    public record Cache(
            @JsonProperty("hit_rate_pct") Double hitRatePct,
            long hits,
            long misses,
            @JsonProperty("cost_saved_usd") Double costSavedUsd) { }

    public record Spend(
            @JsonProperty("window_usd") double windowUsd,
            @JsonProperty("by_model") List<ModelSpend> byModel) { }

    public record ModelSpend(String model, double usd) { }

    public record Bandit(
            long decisions,
            @JsonProperty("rewards_delivered") long rewardsDelivered,
            @JsonProperty("params_age_seconds") Double paramsAgeSeconds) { }
}
