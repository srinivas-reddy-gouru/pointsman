package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * P6c — the convergence view's read side: {@code decision_log} bucket-aggregated over time, per
 * (task_type, arm, bucket). ON-DEMAND, no rollup — the Phase-0 probe proved the aggregate at 500k
 * rows with a deliberately skewed hot tenant: typical tenant 68ms (Bitmap on the V22
 * {@code (tenant, ts DESC)} index), hot tenant (20% of the table) 193ms, operator cross-tenant
 * 761ms — all with container-default {@code work_mem} forcing external sorts, so conservative.
 * No write path, no backfill, no second source of truth.
 *
 * <p><b>Algorithm-agnostic by construction.</b> Thompson ({@code strategy='bandit'}) and LinTS
 * ({@code 'lints'}) both write {@code action} + {@code provenance} + {@code reward} identically, so
 * the aggregate needs zero special-casing — the LinTS fork that shaped P6b does not exist here.
 * Static-strategy rows are excluded ({@code strategy IN ('bandit','lints')}): the surface's claim is
 * "learning-routed traffic", and static rows carry no provenance and no reward to aggregate.
 *
 * <h2>The honesty contract on the wire</h2>
 * <ul>
 *   <li><b>M-MEAN-OVER-SETTLED-ONLY</b> — {@code mean_reward} is computed over settled rows only
 *       ({@code FILTER (WHERE reward_at IS NOT NULL)}), and {@code pending} is surfaced per bucket
 *       so a mean is never silently read against a partial denominator. A bucket with zero settled
 *       rows carries {@code mean_reward: null}, never a fabricated number.</li>
 *   <li><b>M-NO-REGRET</b> (Ruling E) — no regret field exists anywhere in this shape. Share-shift
 *       is an observation, not a counterfactual; the data cannot say the router chose the BEST arm,
 *       only that it increasingly favors one.</li>
 *   <li>Provenance is counted three ways ({@code posterior} / {@code exploration_floor} /
 *       {@code uniform_prior}); rows with any other/null provenance still count in {@code decisions}
 *       — the three shares are of a disclosed total, not a silently-reduced one.</li>
 * </ul>
 */
@Service
public class OpsConvergenceQueryService {

    /** Whitelisted date_trunc units — the granularity is server-computed, never client text. */
    public enum Granularity {
        HOUR("hour"), DAY("day");

        final String unit;

        Granularity(String unit) {
            this.unit = unit;
        }

        @Override
        public String toString() {
            return unit;
        }
    }

    private final JdbcTemplate jdbc;

    public OpsConvergenceQueryService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * The bucket aggregate for a range ending now. {@code tenantScope} null = the operator's
     * cross-tenant view; non-null = the tenant view (the V22 index path). {@code taskType} is an
     * optional residual predicate.
     */
    public List<Bucket> aggregate(UUID tenantScope, String taskType, Granularity granularity,
                                  int rangeDays) {
        List<Object> args = new ArrayList<>();
        StringBuilder where = new StringBuilder(
                " where strategy in ('bandit','lints') and ts >= now() - make_interval(days => ?)");
        args.add(rangeDays);
        if (tenantScope != null) {
            where.append(" and tenant = ?");
            args.add(tenantScope.toString());
        }
        if (taskType != null) {
            where.append(" and task_type = ?");
            args.add(taskType);
        }

        // The unit is enum-owned text (whitelist), never a client value — safe to inline.
        // coalesce(served_arm, action): the share/reward cell belongs to the arm that SERVED
        // and earned the settled reward - when a rule elimination or failure walked the ladder,
        // the sampler's pick (action) never dispatched. Unrewarded rows have no served_arm and
        // honestly fall back to the pick (nothing else is known about them).
        String sql = "select date_trunc('" + granularity.unit + "', ts) as bucket, task_type, "
                + "coalesce(served_arm, action) as action, "
                + "count(*) as decisions, "
                + "count(*) filter (where reward_at is not null) as settled, "
                + "count(*) filter (where reward_at is null) as pending, "
                + "avg(reward) filter (where reward_at is not null) as mean_reward, "
                + "count(*) filter (where provenance = 'posterior') as exploit, "
                + "count(*) filter (where provenance = 'exploration_floor') as explore, "
                + "count(*) filter (where provenance = 'uniform_prior') as cold_start "
                + "from decision_log" + where
                + " group by 1, 2, 3 order by 1, 2, 3";

        return jdbc.query(sql, (rs, i) -> new Bucket(
                rs.getTimestamp("bucket").toInstant(),
                rs.getString("task_type"),
                rs.getString("action"),
                rs.getLong("decisions"),
                rs.getLong("settled"),
                rs.getLong("pending"),
                (Double) rs.getObject("mean_reward"),   // null when settled == 0 — never fabricated
                rs.getLong("exploit"),
                rs.getLong("explore"),
                rs.getLong("cold_start")),
                args.toArray());
    }

    public record BucketPage(List<Bucket> items, long total, int page, int size) { }
    @org.springframework.transaction.annotation.Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public BucketPage aggregatePage(UUID tenantScope, String taskType, Granularity granularity,
                                  int rangeDays, int page, int size, String search) {
        List<Object> args = new ArrayList<>();
        StringBuilder where = new StringBuilder(
                " where strategy in ('bandit','lints') and ts >= now() - make_interval(days => ?)");
        args.add(rangeDays);
        if (tenantScope != null) {
            where.append(" and tenant = ?");
            args.add(tenantScope.toString());
        }
        if (taskType != null) {
            where.append(" and task_type = ?");
            args.add(taskType);
        }

        where.append(" and position(? in lower(concat(coalesce(task_type, ''), ' ', coalesce(served_arm, action, '')))) > 0");
        args.add(search.strip().toLowerCase(java.util.Locale.ROOT));
        long total = jdbc.queryForObject("select count(*) from (select date_trunc('" + granularity.unit
                + "', ts), task_type, coalesce(served_arm, action) from decision_log" + where + " group by 1,2,3) groups", Long.class, args.toArray());
        // The unit is enum-owned text (whitelist), never a client value — safe to inline.
        // coalesce(served_arm, action): the share/reward cell belongs to the arm that SERVED
        // and earned the settled reward - when a rule elimination or failure walked the ladder,
        // the sampler's pick (action) never dispatched. Unrewarded rows have no served_arm and
        // honestly fall back to the pick (nothing else is known about them).
        String sql = "select date_trunc('" + granularity.unit + "', ts) as bucket, task_type, "
                + "coalesce(served_arm, action) as action, "
                + "count(*) as decisions, "
                + "count(*) filter (where reward_at is not null) as settled, "
                + "count(*) filter (where reward_at is null) as pending, "
                + "avg(reward) filter (where reward_at is not null) as mean_reward, "
                + "count(*) filter (where provenance = 'posterior') as exploit, "
                + "count(*) filter (where provenance = 'exploration_floor') as explore, "
                + "count(*) filter (where provenance = 'uniform_prior') as cold_start "
                + "from decision_log" + where
                + " group by 1, 2, 3 order by 1, 2, 3 limit ? offset ?";
        args.add(size); args.add((long)page*size);

        var items = jdbc.query(sql, (rs, i) -> new Bucket(
                rs.getTimestamp("bucket").toInstant(),
                rs.getString("task_type"),
                rs.getString("action"),
                rs.getLong("decisions"),
                rs.getLong("settled"),
                rs.getLong("pending"),
                (Double) rs.getObject("mean_reward"),   // null when settled == 0 — never fabricated
                rs.getLong("exploit"),
                rs.getLong("explore"),
                rs.getLong("cold_start")),
                args.toArray());
        return new BucketPage(items,total,page,size);
    }

    // ── wire shape (snake_case). NO regret field — Ruling E, structurally. ─────────────

    /** One (bucket × task_type × arm) cell. {@code mean_reward} null ⇔ zero settled rows. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Bucket(
            Instant bucket,
            @JsonProperty("task_type") String taskType,
            String arm,
            long decisions,
            long settled,
            long pending,
            @JsonProperty("mean_reward") Double meanReward,
            long exploit,
            long explore,
            @JsonProperty("cold_start") long coldStart) { }
}
