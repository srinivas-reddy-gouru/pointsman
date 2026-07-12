-- Phase A: widen the ledger so it can power the analytics dashboard backend-free —
-- failed requests (status + error type) and latency land beside the success rows.
--
-- THE RULING: one row per CLIENT request, FINAL status. The ladder's attempt-by-attempt
-- story stays in traces (O-6), never in the ledger. Pre-identity failures (401s, bad keys)
-- are NOT here — there is no org to attribute them to; they stay in metrics/logs.
--
--   status     — the HTTP status the client received (SMALLINT, ruled over TEXT: 429/503/402
--                are different dashboard stories; error rate = status >= 400).
--   error_type — the EXISTING error grammar, most specific first: the envelope's code
--                (budget_exhausted, all_allowed_models_unavailable, guardrail_violation, …)
--                falling back to its type (rate_limit_error, api_error, …). NULL on successes.
--   latency_ms — request receipt → response committed (stamped once in RequestCorrelationFilter).
--                NULL on rows older than this migration — never invented.
--
-- Failure rows record tokens 0 / cost 0 (ruled): the columns' semantic is BILLED amounts
-- (NOT NULL DEFAULT 0 by design) — a failed request billed zero tokens and cost the org
-- nothing; SUMs stay clean and success-only aggregation is WHERE status < 400.

ALTER TABLE usage_events ADD COLUMN status     SMALLINT;
ALTER TABLE usage_events ADD COLUMN error_type TEXT;
ALTER TABLE usage_events ADD COLUMN latency_ms BIGINT;

-- Backfill: every pre-existing row was a billable SUCCESS (the recorder only wrote on
-- success before this migration) — status 200 is truthful; latency stays NULL, never invented.
UPDATE usage_events SET status = 200 WHERE status IS NULL;
