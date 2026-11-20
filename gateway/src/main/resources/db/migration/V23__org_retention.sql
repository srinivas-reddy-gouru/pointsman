-- ─────────────────────────────────────────────────────────────────────────────
-- V23 — retention-a: the per-tenant retention knob.
--
-- retention_days governs how long this org's OPERATIONAL data is kept (decision_log rows via the
-- tenant column, budget_rollup rows via the denormalized org_id). NULL = the gateway default
-- (illg.retention.tenant-default-days, 365). The API enforces a 30-day floor (reject, never clamp —
-- the V21 budget_window precedent: configured must equal effective), pinned to the longest dashboard
-- read window (the convergence view reads 30 days).
--
-- Two deliberate asymmetries, ruled at Phase-0:
--   * decision_log is ADDITIONALLY capped by the operator knob illg.decision-log.retention-days
--     (default 30) — effective = min(tenant value, cap). The P6a index ruling and the P6c probe were
--     proven against a 30-day decision_log (see V22's comment); the cap keeps that envelope true by
--     default and makes raising it a deliberate operator act, not a tenant side effect.
--   * usage_events (the billable-request ledger) is NOT governed by this column at all — it has its
--     own operator-only knob (illg.retention.usage-events-days, default 730, floor 365). A tenant
--     must not be able to shorten the operator's billing record.
-- ─────────────────────────────────────────────────────────────────────────────

ALTER TABLE organizations ADD COLUMN retention_days INTEGER;

COMMENT ON COLUMN organizations.retention_days IS
    'Operational-data retention for this org (decision_log capped by illg.decision-log.retention-days; '
    'budget_rollup uncapped). NULL = gateway default (365). API floor: 30 (rejected below, never clamped). '
    'usage_events is deliberately NOT governed here — operator-only knob.';
