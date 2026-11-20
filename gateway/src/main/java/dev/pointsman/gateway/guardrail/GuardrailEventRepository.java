package dev.pointsman.gateway.guardrail;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Spring Data repository for the {@link GuardrailEvent} evidence trail. */
public interface GuardrailEventRepository extends JpaRepository<GuardrailEvent, UUID> {

    interface Degradation { String getGuardrailName(); Instant getOccurredAt(); java.util.Map<String,Object> getDetail(); }
    @org.springframework.data.jpa.repository.Query("select e.guardrailName as guardrailName, e.occurredAt as occurredAt, e.detail as detail from GuardrailEvent e where e.guardrailName in :names and e.action = 'degraded' and e.occurredAt >= :since and e.occurredAt <= :until order by e.occurredAt, e.id")
    org.springframework.data.domain.Slice<Degradation> degradationPage(@org.springframework.data.repository.query.Param("since") Instant since,
            @org.springframework.data.repository.query.Param("until") Instant until, @org.springframework.data.repository.query.Param("names") java.util.Collection<String> names, org.springframework.data.domain.Pageable page);

    /**
     * GR-7: the health page's window scan — degradation rows since {@code since}. Deliberately a
     * row fetch with the failed/via split done in Java, NOT JSON-extraction SQL: the split lives in
     * the JSONB {@code detail}, and engine-specific JSON operators are the H2-vs-PG divergence this
     * codebase has been burned by. Degradations are rare by construction (the same reasoning as the
     * page's no-probe declaration), so the fetch is O(few) rows off the
     * {@code idx_guardrail_events_occurred} range scan.
     */
    List<GuardrailEvent> findByActionAndOccurredAtGreaterThanEqual(String action, Instant since);

    /**
     * UX-1: per-rule activity counts over the window — {@code (rule, action, stage) → count}.
     * Unlike the degraded scan above, fires are NOT rare, so these are GROUP BY push-downs over
     * REAL columns (action/stage/tenant_id — no JSON, no engine divergence), O(groups) on the wire
     * instead of O(rows) in the heap.
     */
    @org.springframework.data.jpa.repository.Query("""
            select e.guardrailName, e.action, e.stage, count(e)
            from GuardrailEvent e
            where e.guardrailName in :names and e.action in :actions and e.occurredAt >= :since
            group by e.guardrailName, e.action, e.stage""")
    List<Object[]> countByRuleActionStage(java.util.Collection<String> actions, Instant since, java.util.Collection<String> names);

    /** UX-1: flag attribution — {@code (rule, tenant) → count} for ruling B's per-org concentration. */
    @org.springframework.data.jpa.repository.Query(value = """
            select guardrail_name, tenant_id, n from (
              select guardrail_name, tenant_id, count(*) as n,
                row_number() over (partition by guardrail_name order by count(*) desc, coalesce(tenant_id, '~')) as rank_no
              from guardrail_events where guardrail_name in (:names) and action = 'flag' and occurred_at >= :since
              group by guardrail_name, tenant_id
            ) ranked where rank_no <= 3
            """, nativeQuery = true)
    List<Object[]> flagCountsByRuleAndTenant(Instant since, java.util.Collection<String> names);

    /** UX-1: the earliest flag per rule in the window — ruling A's "evidence since" datum. */
    @org.springframework.data.jpa.repository.Query("""
            select e.guardrailName, min(e.occurredAt)
            from GuardrailEvent e
            where e.guardrailName in :names and e.action = 'flag' and e.occurredAt >= :since
            group by e.guardrailName""")
    List<Object[]> earliestFlagByRule(Instant since, java.util.Collection<String> names);
}
