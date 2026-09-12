package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Phase B — the ledger aggregations behind {@code /admin/observe/analytics/*}. Server-side ONLY:
 * the browser never receives raw rows for chart data.
 *
 * <p><b>The org predicate in every statement IS the tenant boundary</b> (the P4a rule, re-stated
 * for aggregates: a dropped predicate doesn't leak rows, it leaks SUMS — foreign traffic inflates
 * every number). Native SQL: buckets need {@code date_trunc}, error math needs filtered
 * aggregates, latency needs {@code percentile_cont} — all three probed on the test H2 (2.3.232,
 * PostgreSQL mode) AND passed live on Postgres (the Phase-A H2-vs-PG lesson, applied).
 *
 * <p>Honest-data rules baked into the SQL:
 * <ul>
 *   <li>money/token averages and sums are SUCCESS-ONLY ({@code status < 400}) — failure rows
 *       carry truthful zeros that must never dilute an average;</li>
 *   <li>request counts and error rates INCLUDE failures (that's their point);</li>
 *   <li>latency includes failures (a denial's 8ms is real) but EXCLUDES NULL (pre-V14 rows) —
 *       never coalesced to zero;</li>
 *   <li>cache cost-saved is an ESTIMATE (hit tokens × CURRENT registry prices — prices drift);
 *       the UI labels it; the hit-vs-miss latency delta beside it is estimate-free.</li>
 * </ul>
 */
@Service
public class AnalyticsQueryService {

    private final JdbcTemplate jdbc;
    private final ModelRegistry registry;

    public AnalyticsQueryService(JdbcTemplate jdbc, ModelRegistry registry) {
        this.jdbc = jdbc;
        this.registry = registry;
    }

    /** hour buckets for a 24h window, day buckets beyond — server-chosen, whitelisted literal. */
    static String bucketUnit(int windowHours) {
        return windowHours <= 24 ? "hour" : "day";
    }

    /** avg()/percentile_cont come back as BigDecimal (H2 AND PG numerics) — never cast, convert. */
    private static Double dbl(Object o) {
        return o == null ? null : ((Number) o).doubleValue();
    }

    // ── Overview ───────────────────────────────────────────────────────────────

    public record Bucket(Instant t, long requests, long failures, BigDecimal spend, long tokens,
                         long promptTokens, long completionTokens,
                         Double meanLatencyMs, Double p50LatencyMs, Double p95LatencyMs) { }

    public List<Bucket> overviewSeries(UUID org, Instant from, String unit) {
        return jdbc.query("""
                select date_trunc('%s', created_at) as bucket,
                       count(*) as requests,
                       count(*) filter (where status >= 400) as failures,
                       coalesce(sum(cost_usd) filter (where origin = 'UPSTREAM'), 0) as spend,
                       coalesce(sum(total_tokens) filter (where status < 400), 0) as tokens,
                       coalesce(sum(prompt_tokens) filter (where status < 400), 0) as prompt_tokens,
                       coalesce(sum(completion_tokens) filter (where status < 400), 0) as completion_tokens,
                       avg(latency_ms) filter (where latency_ms is not null) as mean_latency,
                       percentile_cont(0.5) within group (order by latency_ms)
                           filter (where latency_ms is not null) as p50_latency,
                       percentile_cont(0.95) within group (order by latency_ms)
                           filter (where latency_ms is not null) as p95_latency
                from usage_events
                where org_id = ? and created_at >= ?
                group by 1 order by 1""".formatted(unit),
                (rs, i) -> new Bucket(rs.getTimestamp(1).toInstant(), rs.getLong(2), rs.getLong(3),
                        rs.getBigDecimal(4), rs.getLong(5), rs.getLong(6), rs.getLong(7),
                        dbl(rs.getObject(8)), dbl(rs.getObject(9)), dbl(rs.getObject(10))),
                org, Timestamp.from(from));
    }

    public record Totals(long requests, long failures, BigDecimal spend, long tokens,
                         Double meanLatencyMs, Double p95LatencyMs) { }

    public Totals totals(UUID org, Instant from) {
        return totals(org, from, Instant.now().plusSeconds(60));
    }

    /**
     * B.1: the bounded {@code [from, to)} shape — called twice per Overview (current window and
     * the SAME-LENGTH window immediately before, for the Stripe-card deltas). The org predicate
     * guards BOTH calls: a leaked prior window corrupts every delta silently (M-AGG-LEAK's
     * prior-window extension).
     */
    public Totals totals(UUID org, Instant from, Instant to) {
        return jdbc.queryForObject("""
                select count(*) as requests,
                       count(*) filter (where status >= 400) as failures,
                       coalesce(sum(cost_usd) filter (where origin = 'UPSTREAM'), 0) as spend,
                       coalesce(sum(total_tokens) filter (where status < 400), 0) as tokens,
                       avg(latency_ms) filter (where latency_ms is not null) as mean_latency,
                       percentile_cont(0.95) within group (order by latency_ms)
                           filter (where latency_ms is not null) as p95_latency
                from usage_events
                where org_id = ? and created_at >= ? and created_at < ?""",
                (rs, i) -> new Totals(rs.getLong(1), rs.getLong(2), rs.getBigDecimal(3), rs.getLong(4),
                        dbl(rs.getObject(5)), dbl(rs.getObject(6))),
                org, Timestamp.from(from), Timestamp.from(to));
    }

    /**
     * B.1: per-group request sparklines — ONE query for every group × bucket (never N+1),
     * joined into the group rows by the controller. Same org predicate, same whitelist.
     */
    public Map<String, List<long[]>> groupSparklines(UUID org, Instant from, String unit, String dimension) {
        String column = switch (dimension) {
            case "provider" -> "provider";
            case "key" -> "cast(api_key_id as varchar)";
            default -> "model";
        };
        Map<String, List<long[]>> out = new java.util.LinkedHashMap<>();
        jdbc.query("""
                select %s as dim, date_trunc('%s', created_at) as bucket, count(*) as requests
                from usage_events
                where org_id = ? and created_at >= ?
                group by 1, 2 order by 1, 2""".formatted(column, unit),
                rs -> {
                    out.computeIfAbsent(rs.getString(1), k -> new java.util.ArrayList<>())
                       .add(new long[] { rs.getTimestamp(2).toInstant().getEpochSecond(), rs.getLong(3) });
                },
                org, Timestamp.from(from));
        return out;
    }

    // ── The group-by workhorse (model / provider / api_key_id) ────────────────

    public record GroupRow(String value, long requests, long failures,
                           long promptTokens, long completionTokens,
                           BigDecimal cost, Double avgTokens,
                           Double meanLatencyMs, Double p95LatencyMs, Instant lastSeen) { }

    /** {@code dimension} is a WHITELISTED column literal — never caller input verbatim. */
    public List<GroupRow> groupBy(UUID org, Instant from, String dimension) {
        String column = switch (dimension) {
            case "provider" -> "provider";
            case "key" -> "cast(api_key_id as varchar)";
            default -> "model";
        };
        return jdbc.query("""
                select %s as dim,
                       count(*) as requests,
                       count(*) filter (where status >= 400) as failures,
                       coalesce(sum(prompt_tokens) filter (where status < 400), 0) as prompt_tokens,
                       coalesce(sum(completion_tokens) filter (where status < 400), 0) as completion_tokens,
                       coalesce(sum(cost_usd) filter (where origin = 'UPSTREAM'), 0) as cost,
                       avg(total_tokens) filter (where status < 400) as avg_tokens,
                       avg(latency_ms) filter (where latency_ms is not null) as mean_latency,
                       percentile_cont(0.95) within group (order by latency_ms)
                           filter (where latency_ms is not null) as p95_latency,
                       max(created_at) as last_seen
                from usage_events
                where org_id = ? and created_at >= ?
                group by 1 order by requests desc""".formatted(column),
                (rs, i) -> new GroupRow(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4),
                        rs.getLong(5), rs.getBigDecimal(6), dbl(rs.getObject(7)),
                        dbl(rs.getObject(8)), dbl(rs.getObject(9)),
                        rs.getTimestamp(10).toInstant()),
                org, Timestamp.from(from));
    }

    // ── Cache economics ────────────────────────────────────────────────────────

    public record CacheStats(long hits, long misses,
                             Double hitMeanLatencyMs, Double missMeanLatencyMs,
                             List<Bucket> hitSeries, BigDecimal savedEstimateUsd) { }

    public CacheStats cache(UUID org, Instant from, String unit) {
        var row = jdbc.queryForObject("""
                select count(*) filter (where cache_hit) as hits,
                       count(*) filter (where not cache_hit and status < 400) as misses,
                       avg(latency_ms) filter (where cache_hit and latency_ms is not null) as hit_latency,
                       avg(latency_ms) filter (where not cache_hit and status < 400 and latency_ms is not null) as miss_latency
                from usage_events
                where org_id = ? and created_at >= ?""",
                (rs, i) -> new Object[] { rs.getLong(1), rs.getLong(2), rs.getObject(3), rs.getObject(4) },
                org, Timestamp.from(from));

        List<Bucket> series = jdbc.query("""
                select date_trunc('%s', created_at) as bucket,
                       count(*) filter (where cache_hit) as hits,
                       count(*) filter (where not cache_hit and status < 400) as misses,
                       cast(0 as numeric) as spend, cast(0 as bigint) as tokens
                from usage_events
                where org_id = ? and created_at >= ?
                group by 1 order by 1""".formatted(unit),
                (rs, i) -> new Bucket(rs.getTimestamp(1).toInstant(), rs.getLong(2), rs.getLong(3),
                        rs.getBigDecimal(4), rs.getLong(5), 0, 0, null, null, null),
                org, Timestamp.from(from));

        return new CacheStats((Long) row[0], (Long) row[1], dbl(row[2]), dbl(row[3]),
                series, savedEstimate(org, from));
    }

    /**
     * The Q3(a) ruling: hit tokens × the model's CURRENT registry prices — an ESTIMATE (prices
     * drift since the hit); the UI must label it. Hit rows record real token counts with cost 0
     * (the P3-verified shape), so this is the avoided provider spend at today's rates.
     */
    private BigDecimal savedEstimate(UUID org, Instant from) {
        List<Map<String, Object>> perModel = jdbc.queryForList("""
                select model, sum(prompt_tokens) as pt, sum(completion_tokens) as ct
                from usage_events
                where org_id = ? and created_at >= ? and cache_hit
                group by model""",
                org, Timestamp.from(from));
        RegistrySnapshot snapshot = registry.snapshot();
        BigDecimal saved = BigDecimal.ZERO;
        for (var m : perModel) {
            RegistrySnapshot.ModelEntry entry = snapshot.models().get((String) m.get("model"));
            if (entry == null || entry.inputPer1k() == null || entry.outputPer1k() == null) {
                continue;   // unpriced/unknown model: contribute nothing, never invent
            }
            BigDecimal pt = new BigDecimal(String.valueOf(m.get("pt")));
            BigDecimal ct = new BigDecimal(String.valueOf(m.get("ct")));
            saved = saved.add(pt.multiply(entry.inputPer1k()).add(ct.multiply(entry.outputPer1k()))
                    .divide(BigDecimal.valueOf(1000), 6, RoundingMode.HALF_UP));
        }
        return saved;
    }

    // ── Errors ─────────────────────────────────────────────────────────────────

    public record ErrorCount(String key, long count) { }

    public List<ErrorCount> errorsByType(UUID org, Instant from) {
        return jdbc.query("""
                select coalesce(error_type, 'unknown') as k, count(*)
                from usage_events where org_id = ? and created_at >= ? and status >= 400
                group by 1 order by 2 desc""",
                (rs, i) -> new ErrorCount(rs.getString(1), rs.getLong(2)), org, Timestamp.from(from));
    }

    public List<ErrorCount> errorsByStatus(UUID org, Instant from) {
        return jdbc.query("""
                select cast(status as varchar) as k, count(*)
                from usage_events where org_id = ? and created_at >= ? and status >= 400
                group by 1 order by 2 desc""",
                (rs, i) -> new ErrorCount(rs.getString(1), rs.getLong(2)), org, Timestamp.from(from));
    }

    public List<ErrorCount> errorsByModel(UUID org, Instant from) {
        return jdbc.query("""
                select coalesce(model, '(none)') as k, count(*)
                from usage_events where org_id = ? and created_at >= ? and status >= 400
                group by 1 order by 2 desc""",
                (rs, i) -> new ErrorCount(rs.getString(1), rs.getLong(2)), org, Timestamp.from(from));
    }
}
