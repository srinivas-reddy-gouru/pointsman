package dev.pointsman.gateway.tenancy;

import dev.pointsman.gateway.identity.ApiKey;
import dev.pointsman.gateway.identity.ApiKeyRepository;
import dev.pointsman.gateway.identity.App;
import dev.pointsman.gateway.identity.AppRepository;
import dev.pointsman.gateway.identity.LimitClamp;
import dev.pointsman.gateway.identity.Organization;
import dev.pointsman.gateway.identity.OrganizationRepository;
import dev.pointsman.gateway.identity.User;
import dev.pointsman.gateway.identity.UserRepository;
import dev.pointsman.gateway.ratelimit.RateLimitProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Slice 3a — the spend rollup: pre-aggregates {@code usage_events} spend per entity for the current budget
 * window and denormalizes the RESOLVED effective budget + utilization, so the flat ops view's headline
 * filter ("over 80% of effective budget") is an indexed column comparison instead of an O(N × chain)
 * resolve at query load. DISPLAY-ONLY — enforcement keeps its own authoritative spend (the Redis counter +
 * {@link dev.pointsman.gateway.ratelimit.LedgerBudgetOracle}); this is eventually consistent (see {@code as_of}),
 * never in the enforcement path.
 *
 * <h2>The topological O(N) effective sweep</h2>
 * A flat list spans many parents, so effective can't be one {@code ceilingFor}. But a node's effective is
 * {@code min(own, nearest-present-parent's effective)} — and the parent's effective already folds ITS whole
 * chain. So resolving org → app → user → key in order, each entity is one {@link LimitClamp#tighterOf} call
 * against its already-resolved parent: O(active + ancestors), not O(N × chain), and byte-identical to
 * {@link LimitClamp} because it calls the same primitive (M-SWEEP-MATCHES-CLAMP). The chain is RAGGED — a
 * user may have no app (org-direct), a key no user (standalone) or neither (org-direct) — so each level
 * takes its NEAREST present parent, never silently skipping to global (M-SWEEP-RAGGED-CHAIN).
 */
@Service
public class BudgetRollupService {

    private final dev.pointsman.gateway.core.store.LimitRuleRepository limitRules;

    private static final Logger log = LoggerFactory.getLogger(BudgetRollupService.class);
    private static final BigDecimal MICROS = new BigDecimal(1_000_000);

    // One UNION-ALL scan per level over the current window; portable across the test H2-in-PG-mode and PG.
    // spend is the sum over UPSTREAM rows (V48, ruling R1: a coalesced follower and a cache hit are
    // deliveries, not provider calls); cnt stays the count of every delivery. A CASE rather than a
    // FILTER clause, for the H2 half of that portability.
    private static final String AGGREGATE_SQL = """
            select 'ORG'  as entity_type, org_id     as entity_id, org_id, sum(case when origin = 'UPSTREAM' then cost_usd else 0 end) as spend, count(*) as cnt
              from usage_events where created_at >= ? and org_id     is not null group by org_id
            union all
            select 'APP',  app_id,     org_id, sum(case when origin = 'UPSTREAM' then cost_usd else 0 end), count(*)
              from usage_events where created_at >= ? and app_id     is not null group by app_id, org_id
            union all
            select 'USER', user_id,    org_id, sum(case when origin = 'UPSTREAM' then cost_usd else 0 end), count(*)
              from usage_events where created_at >= ? and user_id    is not null group by user_id, org_id
            union all
            select 'KEY',  api_key_id, org_id, sum(case when origin = 'UPSTREAM' then cost_usd else 0 end), count(*)
              from usage_events where created_at >= ? and api_key_id is not null group by api_key_id, org_id
            """;

    private final JdbcTemplate jdbc;
    private final OrganizationRepository orgs;
    private final AppRepository apps;
    private final UserRepository users;
    private final ApiKeyRepository apiKeys;
    private final long windowMillis;
    private final BigDecimal globalBudgetDollars;   // top of every chain (null = no global cap)

    public BudgetRollupService(JdbcTemplate jdbc, OrganizationRepository orgs, AppRepository apps,
                               UserRepository users, ApiKeyRepository apiKeys, RateLimitProperties props,
                               dev.pointsman.gateway.core.store.LimitRuleRepository limitRules) {
        this.limitRules = limitRules;
        this.jdbc = jdbc;
        this.orgs = orgs;
        this.apps = apps;
        this.users = users;
        this.apiKeys = apiKeys;
        this.windowMillis = props.getBudgetWindowMillis();
        this.globalBudgetDollars = props.getGlobalBudgetMicros() == null
                ? null : new BigDecimal(props.getGlobalBudgetMicros()).divide(MICROS);
    }

    /** The periodic driver (RegistryReconciler pattern) — interval-configurable, off the hot path. */
    @Scheduled(fixedDelayString = "${pointsman.rollup.interval-ms:60000}",
               initialDelayString = "${pointsman.rollup.interval-ms:60000}")
    public void scheduledRebuild() {
        // M-4: ONE instance rebuilds. All N used to DELETE and batch-INSERT the same composite-PK
        // rows every sixty seconds - convergent, but with real lock contention and a live risk of
        // unique-violation and deadlock turbulence whose visible symptom was this method's own
        // warning recurring on N-1 instances. A losing instance counts and says nothing.
        Runnable body = () -> {
            try {
                rebuild(Instant.now());
            } catch (RuntimeException e) {
                log.warn("Budget rollup rebuild failed (display-only; next tick retries): {}", e.toString());
            }
        };
        if (jobLock == null) {
            body.run();   // hand-built fixtures: no lock, single instance
            return;
        }
        jobLock.runExclusively("budget-rollup", body);
    }

    /** M-4's lock; setter-injected so the hand-built fixtures keep their constructor. */
    private volatile dev.pointsman.gateway.config.SharedJobLock jobLock;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setJobLock(dev.pointsman.gateway.config.SharedJobLock jobLock) {
        this.jobLock = jobLock;
    }

    /** One aggregation record from {@link #AGGREGATE_SQL}. */
    private record Agg(String type, UUID id, UUID orgId, BigDecimal spend, long count) {}

    /**
     * Rebuild the rollup for the window containing {@code now}: aggregate spend per entity, resolve each
     * entity's effective budget (the sweep), and replace this window's rows (DELETE + batch INSERT — portable
     * and idempotent). Returns the number of rollup rows written.
     */
    @Transactional
    public int rebuild(Instant now) {
        Instant windowStart = Instant.ofEpochMilli((now.toEpochMilli() / windowMillis) * windowMillis);
        Timestamp ws = Timestamp.from(windowStart);

        List<Agg> aggs = jdbc.query(AGGREGATE_SQL,
                (rs, i) -> new Agg(rs.getString("entity_type"), rs.getObject("entity_id", UUID.class),
                        rs.getObject("org_id", UUID.class), rs.getBigDecimal("spend"), rs.getLong("cnt")),
                ws, ws, ws, ws);

        jdbc.update("delete from budget_rollup where window_start = ?", ws);   // idempotent rebuild of this window
        if (aggs.isEmpty()) {
            return 0;
        }

        Effective eff = resolveEffective(aggs);
        Timestamp asOf = Timestamp.from(now);
        List<Object[]> rows = new ArrayList<>(aggs.size());
        for (Agg a : aggs) {
            Long effMicros = toMicros(eff.forEntity(a.type(), a.id()));
            long spendMicros = a.spend() == null ? 0L : a.spend().multiply(MICROS).setScale(0, RoundingMode.HALF_UP).longValueExact();
            Double util = (effMicros != null && effMicros > 0) ? (double) spendMicros / effMicros : null;   // NULL = uncapped
            rows.add(new Object[]{a.type(), a.id(), ws, a.orgId(), spendMicros, a.count(), effMicros, util, asOf});
        }
        jdbc.batchUpdate("""
                insert into budget_rollup
                    (entity_type, entity_id, window_start, org_id, spend_micros, request_count,
                     effective_budget_micros, utilization, as_of)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, rows);
        return rows.size();
    }

    /** The four per-level effective maps (dollars), plus a type-dispatched lookup for the active rows. */
    private record Effective(Map<UUID, BigDecimal> org, Map<UUID, BigDecimal> app,
                             Map<UUID, BigDecimal> user, Map<UUID, BigDecimal> key) {
        BigDecimal forEntity(String type, UUID id) {
            return switch (type) {
                case "ORG" -> org.get(id);
                case "APP" -> app.get(id);
                case "USER" -> user.get(id);
                default -> key.get(id);
            };
        }
    }

    /**
     * Resolve each active entity's effective budget by a downward sweep. Fetches the active entities and
     * their ancestor chains (bounded by activity), then folds org → app → user → key — each level's
     * effective = {@code tighterOf(own, nearest-present-parent's already-resolved effective)}.
     */
    private Effective resolveEffective(List<Agg> aggs) {
        Set<UUID> activeOrgIds = new HashSet<>(), activeAppIds = new HashSet<>(),
                  activeUserIds = new HashSet<>(), activeKeyIds = new HashSet<>();
        for (Agg a : aggs) {
            switch (a.type()) {
                case "ORG" -> activeOrgIds.add(a.id());
                case "APP" -> activeAppIds.add(a.id());
                case "USER" -> activeUserIds.add(a.id());
                default -> activeKeyIds.add(a.id());
            }
        }

        // Fetch active entities + the ancestors they reference (each level pulls in the next level up).
        List<ApiKey> keyEntities = apiKeys.findAllById(activeKeyIds);
        Set<UUID> userIds = new HashSet<>(activeUserIds);
        keyEntities.forEach(k -> { if (k.getUserId() != null) userIds.add(k.getUserId()); });
        List<User> userEntities = users.findAllById(userIds);

        Set<UUID> appIds = new HashSet<>(activeAppIds);
        keyEntities.forEach(k -> { if (k.getAppId() != null) appIds.add(k.getAppId()); });
        userEntities.forEach(u -> { if (u.getAppId() != null) appIds.add(u.getAppId()); });
        List<App> appEntities = apps.findAllById(appIds);

        Set<UUID> orgIds = new HashSet<>(activeOrgIds);
        keyEntities.forEach(k -> { if (k.getOrgId() != null) orgIds.add(k.getOrgId()); });
        userEntities.forEach(u -> { if (u.getOrgId() != null) orgIds.add(u.getOrgId()); });
        appEntities.forEach(a -> { if (a.getOrgId() != null) orgIds.add(a.getOrgId()); });
        List<Organization> orgEntities = orgs.findAllById(orgIds);

        // Own budgets re-sourced: each level's values batch-read from its RULE rows (the only
        // place a budget lives since the columns retired) - one query per level, O(N) held.
        Map<UUID, BigDecimal> orgOwn = ownBudgets("org", orgEntities.stream().map(Organization::getId).toList());
        Map<UUID, BigDecimal> appOwn = ownBudgets("app", appEntities.stream().map(App::getId).toList());
        Map<UUID, BigDecimal> userOwn = ownBudgets("user", userEntities.stream().map(User::getId).toList());
        Map<UUID, BigDecimal> keyOwn = ownBudgets("key", keyEntities.stream().map(ApiKey::getId).toList());

        // The sweep: parent-effective is ALREADY resolved when a level reads it (org → app → user → key).
        Map<UUID, BigDecimal> orgEff = new HashMap<>();
        for (Organization o : orgEntities) {
            orgEff.put(o.getId(), LimitClamp.tighterOf(orgOwn.get(o.getId()), globalBudgetDollars));
        }
        Map<UUID, BigDecimal> appEff = new HashMap<>();
        for (App a : appEntities) {
            appEff.put(a.getId(), LimitClamp.tighterOf(appOwn.get(a.getId()), orgEff.get(a.getOrgId())));
        }
        Map<UUID, BigDecimal> userEff = new HashMap<>();
        for (User u : userEntities) {
            // RAGGED: an org-direct user (no app) inherits the ORG's effective, never global.
            BigDecimal parent = u.getAppId() != null ? appEff.get(u.getAppId()) : orgEff.get(u.getOrgId());
            userEff.put(u.getId(), LimitClamp.tighterOf(userOwn.get(u.getId()), parent));
        }
        Map<UUID, BigDecimal> keyEff = new HashMap<>();
        for (ApiKey k : keyEntities) {
            // RAGGED: user → else app → else org — the nearest present ancestor.
            BigDecimal parent = k.getUserId() != null ? userEff.get(k.getUserId())
                    : k.getAppId() != null ? appEff.get(k.getAppId()) : orgEff.get(k.getOrgId());
            keyEff.put(k.getId(), LimitClamp.tighterOf(keyOwn.get(k.getId()), parent));
        }
        return new Effective(orgEff, appEff, userEff, keyEff);
    }

    /** One level's own budgets, batch-read from the rule rows by derived id. */
    private Map<UUID, BigDecimal> ownBudgets(String level, List<UUID> rowIds) {
        Map<UUID, BigDecimal> out = new HashMap<>();
        for (UUID rowId : rowIds) {
            limitRules.findById(dev.pointsman.gateway.core.store.Derivation.limitRuleId(level, "budget", rowId))
                    .ifPresent(e -> out.put(rowId, e.toDomain().budget()));
        }
        return out;
    }

    private static Long toMicros(BigDecimal dollars) {
        return dollars == null ? null : dollars.multiply(MICROS).setScale(0, RoundingMode.HALF_UP).longValueExact();
    }
}
