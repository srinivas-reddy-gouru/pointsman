package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.routing.bandit.RewardProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * P6a — the decision feed's read side ({@code GET /admin/ops/decisions}): raw {@code decision_log}
 * rows, newest first, filtered by tenant (server-injected) + the residual predicates (provenance,
 * task_type, strategy — Ruling D: bounded scan, no extra index columns). One page, one query, plus
 * a count. The V22 composite {@code (tenant, ts DESC)} serves the tenant-scoped view; the V8
 * {@code (ts)} index serves the operator view.
 *
 * <h2>The honesty contract on the wire (Ruling C)</h2>
 * <ul>
 *   <li>{@code reward_at == null} → PENDING. {@code reward} is null too — the wire never turns a
 *       pending decision into a zero (M-REWARD-PENDING-NOT-ZERO's backend half).</li>
 *   <li>{@code reward_at != null && reward == 0.0} → a genuine settled zero (the error_penalty
 *       short-circuit) — a real value, distinct from pending.</li>
 *   <li>{@code posteriors} / {@code reward_components} / {@code candidates} are stored as TEXT
 *       JSON; they are parsed here and passed as JSON trees. A row whose blob fails to parse
 *       carries {@code null} for that field — the UI renders an honest absence, never a guess.</li>
 *   <li>{@code weights} (Ruling F) — the ACTIVE reward weights for THIS row's tenant
 *       ({@link RewardProperties#weightFor}), attached only to settled rows. They are the current
 *       config, not the config at decision time; the UI labels them so.</li>
 * </ul>
 */
@Service
public class OpsDecisionQueryService {

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final RewardProperties rewardProps;

    public OpsDecisionQueryService(JdbcTemplate jdbc, ObjectMapper mapper, RewardProperties rewardProps) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.rewardProps = rewardProps;
    }

    /**
     * One page of the feed. {@code tenantScope} null = the operator's cross-tenant view (includes
     * the null-tenant static-strategy rows — Ruling A); non-null = the tenant view, which scopes to
     * {@code tenant = :org} and therefore naturally to bandit-routed traffic (static rows carry no
     * tenant). Filters arrive pre-whitelisted from the controller.
     */
    public DecisionPage page(UUID tenantScope, String provenance, String taskType, String strategy,
                             int page, int size) {
        return page(tenantScope,provenance,taskType,strategy,page,size,false);
    }

    @org.springframework.transaction.annotation.Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public DecisionPage metadataPage(UUID tenantScope,String provenance,String taskType,String strategy,int page,int size) {
        return page(tenantScope,provenance,taskType,strategy,page,size,true);
    }
    private DecisionPage page(UUID tenantScope,String provenance,String taskType,String strategy,int page,int size,boolean metadata) {
        List<Object> args = new ArrayList<>();
        StringBuilder where = new StringBuilder(" where 1=1");
        if (tenantScope != null) {
            where.append(" and tenant = ?");
            args.add(tenantScope.toString());   // decision_log.tenant is TEXT (org uuid as string)
        }
        if (provenance != null) {
            where.append(" and provenance = ?");
            args.add(provenance);
        }
        if (taskType != null) {
            where.append(" and task_type = ?");
            args.add(taskType);
        }
        if (strategy != null) {
            where.append(" and strategy = ?");
            args.add(strategy);
        }

        Long total = jdbc.queryForObject("select count(*) from decision_log" + where, Long.class, args.toArray());
        long totalItems = total == null ? 0 : total;
        int totalPages = (int) ((totalItems + size - 1) / size);

        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(size);
        pageArgs.add(page * size);
        List<DecisionRow> rows = jdbc.query(
                columns(metadata) + " from decision_log" + where + " order by ts desc, decision_id desc limit ? offset ?",
                (rs,i)->row(rs),
                pageArgs.toArray());

        return new DecisionPage(rows, page, size, totalItems, totalPages);
    }

    /** The active per-tenant weight for each component present in the breakdown (+ the cost weight rule). */
    private String columns(boolean metadata) {
        return "select decision_id,ts,tenant,task_type,strategy,provenance,action,served_arm,propensity,params_version,reward,latency_ms,cost_usd,feedback_score,feedback_revision,feedback_state,reward_at,"
                +(metadata?"null as candidates,null as posteriors,null as reward_components":"candidates,posteriors,reward_components");
    }
    private DecisionRow row(java.sql.ResultSet rs) throws java.sql.SQLException {

                    String tenant = rs.getString("tenant");
                    Instant rewardAt = rs.getTimestamp("reward_at") == null
                            ? null : rs.getTimestamp("reward_at").toInstant();
                    JsonNode candidates = parse(rs.getString("candidates"));
                    JsonNode components = parse(rs.getString("reward_components"));
                    return new DecisionRow(
                            rs.getString("decision_id"),
                            rs.getTimestamp("ts").toInstant(),
                            tenant,
                            rs.getString("task_type"),
                            rs.getString("strategy"),
                            rs.getString("provenance"),
                            rs.getString("action"),
                            rs.getString("served_arm"),
                            candidates,
                            candidates != null && candidates.isArray() ? candidates.size() : null,
                            (Double) rs.getObject("propensity"),
                            parse(rs.getString("posteriors")),
                            (Long) rs.getObject("params_version"),
                            (Double) rs.getObject("reward"),
                            (Long) rs.getObject("latency_ms"),
                            (Double) rs.getObject("cost_usd"),
                            (Double) rs.getObject("feedback_score"),
                            (Long) rs.getObject("feedback_revision"),
                            rs.getString("feedback_state"),
                            rewardAt,
                            components,
                            // Ruling F: active weights for THIS tenant, only where there is a settled
                            // breakdown to weigh. Current config, labeled so by the UI.
                            rewardAt != null && components != null ? weightsFor(tenant, components) : null);

    }
    @org.springframework.transaction.annotation.Transactional(readOnly=true)
    public java.util.Optional<DecisionRow> exact(UUID scope,String id) {
        var args=new ArrayList<Object>();args.add(id);
        String predicate=" where decision_id = ?";
        if(scope!=null){predicate+=" and tenant = ?";args.add(scope.toString());}
        return jdbc.query(columns(false)+" from decision_log"+predicate,(rs,n)->row(rs),args.toArray()).stream().findFirst();
    }

    private Map<String, Double> weightsFor(String tenant, JsonNode components) {
        Map<String, Double> weights = new LinkedHashMap<>();
        components.fieldNames().forEachRemaining(name -> weights.put(name,
                RewardProperties.COST.equals(name)
                        ? rewardProps.costWeightFor(tenant)
                        : rewardProps.weightFor(tenant, name)));
        return weights;
    }

    /** TEXT JSON → tree; unparseable/blank → null (an honest absence, never a guess). */
    private JsonNode parse(String json) {
        if (json == null || json.isBlank() || "null".equals(json)) {
            return null;
        }
        try {
            return mapper.readTree(json);
        } catch (Exception e) {
            return null;
        }
    }

    // ── wire shapes (snake_case) ─────────────────────────────────────────────────

    /** One decision. Null {@code reward_at} = pending; {@code reward} is then null too, NEVER 0. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DecisionRow(
            @JsonProperty("decision_id") String decisionId,
            Instant ts,
            String tenant,
            @JsonProperty("task_type") String taskType,
            String strategy,
            String provenance,
            String action,
            @JsonProperty("served_arm") String servedArm,
            JsonNode candidates,
            @JsonProperty("candidate_count") Integer candidateCount,
            Double propensity,
            JsonNode posteriors,
            @JsonProperty("params_version") Long paramsVersion,
            Double reward,
            @JsonProperty("latency_ms") Long latencyMs,
            @JsonProperty("cost_usd") Double costUsd,
            @JsonProperty("feedback_score") Double feedbackScore,
            // F4 (V67): the revision and state (rated / withdrawn) of the caller's feedback as the gateway projected
            // it; both null for a row recorded before revisions were kept, or never rated. Not learner application.
            @JsonProperty("feedback_revision") Long feedbackRevision,
            @JsonProperty("feedback_state") String feedbackState,
            @JsonProperty("reward_at") Instant rewardAt,
            @JsonProperty("reward_components") JsonNode rewardComponents,
            Map<String, Double> weights) { }

    public record DecisionPage(
            List<DecisionRow> items,
            int page,
            int size,
            @JsonProperty("total_items") long totalItems,
            @JsonProperty("total_pages") int totalPages) { }
}
