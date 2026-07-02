-- guardrail_events — the data-plane cousin of admin_audit_events: a durable record of what triggered
-- which guardrail for which tenant ("show me every PII redaction last month" — the evidence a
-- security/compliance review asks for). Until now a Block/redaction was a metric + a WARN line only.
--
-- DELIBERATELY CONTENT-FREE: never the offending content (this table must not become the PII honeypot
-- the PII guardrail exists to prevent) — the guardrail name, stage, action, mode, and a non-sensitive
-- detail (rule code, match metadata) only. Column types mirror the GuardrailEvent entity so
-- ddl-auto: validate keeps booting.
CREATE TABLE guardrail_events (
    id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    occurred_at    TIMESTAMPTZ NOT NULL,
    tenant_id      TEXT,                        -- data-plane tenant scope (org id or "_anon")
    guardrail_name TEXT NOT NULL,               -- e.g. pii / secrets / blocked-pattern
    stage          TEXT NOT NULL,               -- input | output
    action         TEXT NOT NULL,               -- block | redact | flag
    mode           TEXT NOT NULL,               -- enforce | monitor
    detail         JSONB                        -- rule code / match metadata — never matched content
);

CREATE INDEX idx_guardrail_events_occurred ON guardrail_events (occurred_at);
CREATE INDEX idx_guardrail_events_name     ON guardrail_events (guardrail_name, occurred_at);
