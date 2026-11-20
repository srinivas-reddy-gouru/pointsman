-- ─────────────────────────────────────────────────────────────────────────────
-- V21 — config-surface cleanup (the audit slice): kill the dead and document the reserved.
--
-- 1) api_keys.model_limits — DROPPED. Dead schema: never read at enforcement (the per-model override
--    never bound a bucket), and provably empty — every HTTP issue path hard-codes an empty map and the
--    only service writer (updateKeyModels) had no callers. Per-model caps are a tenant-governance
--    concern (hierarchical), so if wanted they return as a DESIGNED feature that composes with the
--    limit clamp — not this key-only JSONB, which predates the clamp architecture.
--
-- 2) budget_window (organizations / apps / users) — KEPT, documented as reserved. Not read by
--    enforcement: every budget counter buckets on the ONE engine-global window
--    (illg.ratelimit.budget-window-millis). The API now rejects writes (400) instead of storing a value
--    that does nothing. The columns stay because they may hold operator-set data from consumers who
--    believed they worked, and they are the natural home if per-level windows is ever designed — a
--    design that must reach the limit clamp: cross-level budget comparisons are only valid because all
--    scopes share one window (a $300/day child under a $5,000/month parent is NOT within it).
-- ─────────────────────────────────────────────────────────────────────────────

ALTER TABLE api_keys DROP COLUMN model_limits;

COMMENT ON COLUMN organizations.budget_window IS
    'RESERVED / UNIMPLEMENTED — never read by enforcement; the engine budget window is global '
    '(illg.ratelimit.budget-window-millis). Writes are rejected by the API (V21). Per-level windows '
    'requires a redesign that reaches the limit clamp (cross-level budget comparisons assume one shared window).';

COMMENT ON COLUMN apps.budget_window IS
    'RESERVED / UNIMPLEMENTED — never read by enforcement; the engine budget window is global '
    '(illg.ratelimit.budget-window-millis). Writes are rejected by the API (V21).';

COMMENT ON COLUMN users.budget_window IS
    'RESERVED / UNIMPLEMENTED — never read by enforcement; the engine budget window is global '
    '(illg.ratelimit.budget-window-millis). Writes are rejected by the API (V21).';
