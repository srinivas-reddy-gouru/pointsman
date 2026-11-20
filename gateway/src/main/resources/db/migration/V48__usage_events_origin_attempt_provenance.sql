-- usage_events: the row says what it is a record OF (September 2026 review, rulings R1 and R2).
--
-- origin: UPSTREAM  - this row's request made its own provider call; its cost_usd IS provider spend.
--         COALESCED - a single-flight follower that shared a leader's answer. A true record of a
--                     delivery (tokens delivered, latency, status), but the provider was paid once,
--                     by the leader, so this row's cost_usd is zero and attempt_id names the
--                     leader's attempt. Provider spend is the sum over UPSTREAM rows; delivery
--                     counts are the sum over all rows.
--         CACHE     - served from the semantic cache; no provider call (cache_hit stays, as the
--                     column every reader already filters on; it is not dropped here).
-- attempt_id: the provider attempt this row settles, minted by the gateway when the provider call
--         completes and before any output transformation, so an output-stage guardrail block still
--         settles the tokens the provider billed. Null on CACHE rows and on pre-migration rows.
-- usage_provenance: OBSERVED  - the provider reported the token counts.
--                   ESTIMATED - the gateway computed them (a stream that completed without a usage
--                               chunk, or an unsettled stream charged its prompt estimate).
--                   UNKNOWN   - nothing is known (a failure row that billed nothing).
--         Kept as its own column so nobody downstream reads an estimate as a provider report.
ALTER TABLE usage_events ADD COLUMN origin TEXT NOT NULL DEFAULT 'UPSTREAM';
ALTER TABLE usage_events ADD COLUMN attempt_id UUID;
ALTER TABLE usage_events ADD COLUMN usage_provenance TEXT NOT NULL DEFAULT 'OBSERVED';

ALTER TABLE usage_events ADD CONSTRAINT usage_events_origin_check
    CHECK (origin IN ('UPSTREAM', 'COALESCED', 'CACHE'));
ALTER TABLE usage_events ADD CONSTRAINT usage_events_usage_provenance_check
    CHECK (usage_provenance IN ('OBSERVED', 'ESTIMATED', 'UNKNOWN'));

UPDATE usage_events SET origin = 'CACHE' WHERE cache_hit = true;
UPDATE usage_events SET usage_provenance = 'ESTIMATED' WHERE error_type = 'settlement_unavailable';
UPDATE usage_events SET usage_provenance = 'UNKNOWN' WHERE status >= 400 AND total_tokens = 0;

COMMENT ON COLUMN usage_events.origin IS
    'UPSTREAM (own provider call; cost_usd is spend) | COALESCED (shared a leader''s answer; cost 0; attempt_id is the leader''s) | CACHE';
COMMENT ON COLUMN usage_events.attempt_id IS
    'The provider attempt this row settles, minted at the provider call before output guardrails; null on cache rows and pre-V48 rows';
COMMENT ON COLUMN usage_events.usage_provenance IS
    'OBSERVED (provider-reported counts) | ESTIMATED (gateway-computed: no usage chunk, or unsettled) | UNKNOWN (a failure that billed nothing)';
