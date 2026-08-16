package dev.pointsman.gateway.guardrail;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Spring Data repository for the {@link GuardrailEvent} evidence trail. */
public interface GuardrailEventRepository extends JpaRepository<GuardrailEvent, UUID> {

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
            where e.action in :actions and e.occurredAt >= :since
            group by e.guardrailName, e.action, e.stage""")
    List<Object[]> countByRuleActionStage(java.util.Collection<String> actions, Instant since);

    /** UX-1: flag attribution — {@code (rule, tenant) → count} for ruling B's per-org concentration. */
    @org.springframework.data.jpa.repository.Query("""
            select e.guardrailName, e.tenantId, count(e)
            from GuardrailEvent e
            where e.action = 'flag' and e.occurredAt >= :since
            group by e.guardrailName, e.tenantId""")
    List<Object[]> flagCountsByRuleAndTenant(Instant since);

    /** UX-1: the earliest flag per rule in the window — ruling A's "evidence since" datum. */
    @org.springframework.data.jpa.repository.Query("""
            select e.guardrailName, min(e.occurredAt)
            from GuardrailEvent e
            where e.action = 'flag' and e.occurredAt >= :since
            group by e.guardrailName""")
    List<Object[]> earliestFlagByRule(Instant since);
}
