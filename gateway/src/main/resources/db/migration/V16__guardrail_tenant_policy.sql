-- P5c: the operator's per-rule lever over tenant autonomy. Additive; an absent/old row
-- defaults to 'tighten_only' (tenants may only make a rule STRICTER, never looser).
--   locked          → tenant overrides for this rule are ignored entirely (effective = global)
--   tighten_only    → the restrict-only clamp applies (default)
--   tenant_may_relax→ the clamp lifts for THIS rule; the tenant's value wins (opt-in autonomy)
ALTER TABLE guardrail_settings
    ADD COLUMN tenant_policy TEXT NOT NULL DEFAULT 'tighten_only';
