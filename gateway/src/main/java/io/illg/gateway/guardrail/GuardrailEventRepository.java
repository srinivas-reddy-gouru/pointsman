package io.illg.gateway.guardrail;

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
}
