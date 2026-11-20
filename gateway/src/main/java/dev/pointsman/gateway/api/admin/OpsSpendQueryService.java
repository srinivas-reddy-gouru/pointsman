package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.identity.ApiKey;
import dev.pointsman.gateway.identity.ApiKeyRepository;
import dev.pointsman.gateway.identity.App;
import dev.pointsman.gateway.identity.AppRepository;
import dev.pointsman.gateway.identity.Organization;
import dev.pointsman.gateway.identity.OrganizationRepository;
import dev.pointsman.gateway.identity.User;
import dev.pointsman.gateway.identity.UserRepository;
import dev.pointsman.gateway.tenancy.BudgetRollupReader;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Slice 3b — the read side of the "Budget usage" flat ops view. Serves {@code GET /admin/ops/spend}:
 * one entity type (ORG | APP | USER | KEY), ranked by utilization or spend, filtered by budget band,
 * for the most recent rolled-up window. Reads {@link dev.pointsman.gateway.tenancy.BudgetRollupService}'s
 * {@code budget_rollup} (3a) — spend, effective budget and utilization are already resolved and
 * indexed, so this is an index-ordered page read, NOT an O(N × chain) resolve at query load.
 *
 * <h2>Two scale-critical shapes (the slice's build-first requirements)</h2>
 * <ul>
 *   <li><b>O(1) freshness</b> — the {@code as_of} line reads the latest window via
 *       {@code ORDER BY window_start DESC LIMIT 1} (index-scan-backward on {@code idx_rollup_window},
 *       one row), never {@code MAX(as_of)} over the whole active set. The rollup writes ONE {@code as_of}
 *       across every row of a window (3a rebuilds it as DELETE-window + INSERT with a single timestamp),
 *       so one row's {@code as_of} is the window's freshness (M-AS-OF-O1).</li>
 *   <li><b>O(page) name hydration</b> — the rollup carries only {@code entity_id}; names live on the
 *       entity tables, fetched by ONE batched {@code findAllById} per page. The entities also carry their
 *       D3 chain ({@code org_id}/{@code app_id}/{@code user_id}), so the drill URL is built without an
 *       extra query.</li>
 * </ul>
 *
 * <p><b>Isolation</b>: the {@code orgScope} is server-injected by the controller (a non-ADMIN's own
 * {@code principal.orgId}, never a client param). A present scope adds {@code AND org_id = ?}, served by
 * {@code idx_rollup_org}. Only whitelisted sorts/filters reach the SQL — every branch is a fixed literal,
 * never interpolated caller input (M-INDEXED-FILTERS-ONLY).
 */
@Service
public class OpsSpendQueryService {

    private static final BigDecimal MICROS = new BigDecimal(1_000_000);

    private final JdbcTemplate jdbc;
    private final BudgetRollupReader rollupReader;
    private final OrganizationRepository orgs;
    private final AppRepository apps;
    private final UserRepository users;
    private final ApiKeyRepository apiKeys;

    public OpsSpendQueryService(JdbcTemplate jdbc, BudgetRollupReader rollupReader,
                                OrganizationRepository orgs, AppRepository apps,
                                UserRepository users, ApiKeyRepository apiKeys) {
        this.jdbc = jdbc;
        this.rollupReader = rollupReader;
        this.orgs = orgs;
        this.apps = apps;
        this.users = users;
        this.apiKeys = apiKeys;
    }

    /**
     * One page of the ops view. {@code orgScope} null = cross-tenant (an operator); non-null =
     * server-injected org filter. {@code filter} ∈ {all, over, near, uncapped}; {@code sort} ∈
     * {util, spend} — both already whitelisted by the controller, re-mapped to fixed literals here.
     */
    public OpsSpendPage page(String entityType, UUID orgScope, String filter, String sort,
                             String search, int page, int size) {
        BudgetRollupReader.Freshness fresh = rollupReader.latestWindow();
        if (fresh == null) {
            return new OpsSpendPage(List.of(), page, size, 0, 0, null, null);   // job never ran → empty state
        }
        Instant asOf = fresh.asOf();
        // Slice 3c: the window-disclosure — set only when the shown window is behind the current wall-clock one.
        Instant staleWindow = rollupReader.isStale(fresh.windowStart(), Instant.now()) ? fresh.windowStart() : null;

        // id-search is an EXACT entity_id match (a PK point lookup) — the rollup has no name column, so a
        // non-uuid search matches nothing (honest: the box says "by id"), never a table-scanning LIKE.
        UUID searchId = null;
        if (search != null && !search.isBlank()) {
            searchId = parseUuid(search.trim());
            if (searchId == null) {
                return new OpsSpendPage(List.of(), page, size, 0, 0, asOf, staleWindow);
            }
        }

        List<Object> args = new ArrayList<>();
        StringBuilder where = new StringBuilder("where entity_type = ? and window_start = ?");
        args.add(entityType);
        args.add(java.sql.Timestamp.from(fresh.windowStart()));
        if (orgScope != null) {
            where.append(" and org_id = ?");
            args.add(orgScope);
        }
        switch (filter) {                                   // fixed literals — never caller input
            case "over" -> where.append(" and utilization >= 1.0");
            case "near" -> where.append(" and utilization >= 0.8");
            case "uncapped" -> where.append(" and effective_budget_micros is null");
            default -> { }                                  // all
        }
        if (searchId != null) {
            where.append(" and entity_id = ?");
            args.add(searchId);
        }

        Long total = jdbc.queryForObject("select count(*) from budget_rollup " + where, Long.class, args.toArray());
        long totalItems = total == null ? 0 : total;
        int totalPages = (int) ((totalItems + size - 1) / size);
        if (totalItems == 0) {
            return new OpsSpendPage(List.of(), page, size, 0, 0, asOf, staleWindow);
        }

        String order = "spend".equals(sort)
                ? " order by spend_micros desc"                 // idx_rollup_spend
                : " order by utilization desc nulls last";      // idx_rollup_util (default)
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(size);
        pageArgs.add(page * size);

        List<Raw> raws = jdbc.query(
                "select entity_id, spend_micros, effective_budget_micros, utilization from budget_rollup "
                        + where + order + " limit ? offset ?",
                (rs, i) -> new Raw(rs.getObject("entity_id", UUID.class), rs.getLong("spend_micros"),
                        (Long) rs.getObject("effective_budget_micros"), (Double) rs.getObject("utilization")),
                pageArgs.toArray());

        List<OpsSpendRow> rows = hydrate(entityType, raws);
        return new OpsSpendPage(rows, page, size, totalItems, totalPages, asOf, staleWindow);
    }

    private record Raw(UUID entityId, long spendMicros, Long effectiveMicros, Double utilization) { }

    /**
     * Hydrate the page: ONE batched {@code findAllById} for the entities (name + D3 chain), plus one more for
     * the distinct org ids (the tenant-name column) — both O(page). The rollup carries ids only; names live
     * on the entity tables.
     */
    private List<OpsSpendRow> hydrate(String entityType, List<Raw> raws) {
        List<UUID> ids = raws.stream().map(Raw::entityId).toList();
        Map<UUID, Ident> byId = new LinkedHashMap<>();
        switch (entityType) {
            case "ORG" -> orgs.findAllById(ids).forEach(o ->
                    byId.put(o.getId(), new Ident(name(o.getName(), o.getId()), o.getId(), null, null)));
            case "APP" -> apps.findAllById(ids).forEach(a ->
                    byId.put(a.getId(), new Ident(name(a.getName(), a.getId()), a.getOrgId(), a.getId(), null)));
            case "USER" -> users.findAllById(ids).forEach(u ->
                    byId.put(u.getId(), new Ident(name(u.getEmail(), u.getId()), u.getOrgId(), u.getAppId(), null)));
            default -> apiKeys.findAllById(ids).forEach(k ->
                    byId.put(k.getId(), new Ident(keyName(k), k.getOrgId(), k.getAppId(), k.getUserId())));
        }

        // the tenant column — one batched lookup over the page's distinct org ids
        List<UUID> orgIds = byId.values().stream().map(Ident::orgId).filter(java.util.Objects::nonNull).distinct().toList();
        Map<UUID, String> orgNames = new java.util.HashMap<>();
        orgs.findAllById(orgIds).forEach(o -> orgNames.put(o.getId(), name(o.getName(), o.getId())));

        List<OpsSpendRow> rows = new ArrayList<>(raws.size());
        for (Raw r : raws) {
            // A rollup row can outlive its entity (deleted after the last window). Skip such orphans rather
            // than invent a name — the aggregate survives raw-row deletion (3a), the entity may not.
            Ident id = byId.get(r.entityId());
            if (id == null) {
                continue;
            }
            rows.add(new OpsSpendRow(entityType, r.entityId(), id.name(),
                    id.orgId(), id.orgId() == null ? null : orgNames.get(id.orgId()), id.appId(), id.userId(),
                    dollars(r.spendMicros()), r.effectiveMicros() == null ? null : dollars(r.effectiveMicros()),
                    r.utilization()));
        }
        return rows;
    }

    private record Ident(String name, UUID orgId, UUID appId, UUID userId) { }

    private static String name(String value, UUID id) {
        return value != null && !value.isBlank() ? value : id.toString().substring(0, 8) + "…";
    }

    /** A key's display name: its label, else its key prefix, else a short id — never blank. */
    private static String keyName(ApiKey k) {
        if (k.getLabel() != null && !k.getLabel().isBlank()) {
            return k.getLabel();
        }
        if (k.getKeyPrefix() != null && !k.getKeyPrefix().isBlank()) {
            return k.getKeyPrefix();
        }
        return k.getId().toString().substring(0, 8) + "…";
    }

    private static BigDecimal dollars(long micros) {
        return new BigDecimal(micros).divide(MICROS);
    }

    private static UUID parseUuid(String s) {
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // ── the wire shapes (snake_case, the shared page envelope + a page-level rollup_as_of) ──

    /** One ops-view row. {@code effective_usd} null = uncapped → the bar renders no track (M-BAR-NO-FAKE-ZERO). */
    public record OpsSpendRow(
            @JsonProperty("entity_type") String entityType,
            @JsonProperty("entity_id") UUID entityId,
            String name,
            @JsonProperty("org_id") UUID orgId,
            @JsonProperty("org_name") String orgName,
            @JsonProperty("app_id") UUID appId,
            @JsonProperty("user_id") UUID userId,
            @JsonProperty("spend_usd") BigDecimal spendUsd,
            @JsonProperty("effective_usd") BigDecimal effectiveUsd,
            Double utilization) { }

    /** The {@link PageResponse} envelope plus the page-level {@code rollup_as_of} (null = job never ran). */
    public record OpsSpendPage(
            List<OpsSpendRow> items,
            int page,
            int size,
            @JsonProperty("total_items") long totalItems,
            @JsonProperty("total_pages") int totalPages,
            @JsonProperty("rollup_as_of") Instant rollupAsOf,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            @JsonProperty("rollup_stale_window") Instant rollupStaleWindow) { }
}
