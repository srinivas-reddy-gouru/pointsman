-- V10: trace correlation on the usage ledger (the OTel-GenAI tracing slice).
--
-- "Store nothing but correlate everything": the gateway persists NO telemetry — traces are
-- export-only — but every spend row carries the trace id of the request that produced it, so a
-- billing question deep-links to its full waterfall in whatever tracing backend the operator runs.
-- Nullable: rows written with tracing off (illg.observability.otel.enabled=false) carry NULL.
--
-- No index: the query direction is row → trace (an operator reading a spend row follows the id
-- into Tempo/Jaeger); trace → rows lookups belong to the tracing backend, not this table.
ALTER TABLE usage_events ADD COLUMN trace_id TEXT;
