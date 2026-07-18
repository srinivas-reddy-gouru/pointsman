-- ─────────────────────────────────────────────────────────────────────────────
-- V22 — P6a (the decision feed): the ONE composite index the read surface needs.
--
-- The feed is "this tenant's decisions, newest first" (the tenant-scoped view) and "all decisions,
-- newest first" (the operator view — served by the existing (ts) index from V8). Provenance,
-- task_type, and algorithm are RESIDUAL predicates on a bounded scan (Ruling D): 30-day retention
-- plus the tenant/time bounds keep the scan cheap, so they earn no index columns.
-- ─────────────────────────────────────────────────────────────────────────────

CREATE INDEX idx_decision_log_tenant_ts ON decision_log (tenant, ts DESC);
