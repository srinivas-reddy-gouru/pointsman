-- ─────────────────────────────────────────────────────────────────────────────
-- V20 — Slice 3a: the spend rollup that makes the flat ops view fast at scale.
--
-- Spend is SUM(usage_events.cost_usd) per scope for the current tumbling budget window. Summing it live
-- per row over 100k+ entities on a page load is the N-scans-on-load anti-pattern; the rollup pre-aggregates
-- it (periodic @Scheduled job, no hot-path write), and — the load-bearing part — carries the RESOLVED
-- effective budget and a generated utilization, so the headline filter ("over 80% of effective budget")
-- is a plain indexed column comparison, not an O(N × chain) resolve at query time.
--
-- DISPLAY-ONLY: enforcement keeps its authoritative spend (the Redis fixed-window counter, with
-- LedgerBudgetOracle's live sum as the fail-closed fallback). This table feeds the ops view + the
-- utilization bar only, so it is eventually consistent (as_of), never in the enforcement path.
-- ─────────────────────────────────────────────────────────────────────────────

CREATE TABLE budget_rollup (
    entity_type   TEXT        NOT NULL,      -- ORG | APP | USER | KEY
    entity_id     UUID        NOT NULL,
    -- One GLOBAL tumbling window (2a: the per-entity budget_window is enforcement-inert). window_start =
    -- floor(now / budgetWindowMillis) * budgetWindowMillis — the same boundary the budget path buckets on.
    window_start  TIMESTAMPTZ NOT NULL,

    org_id        UUID,                       -- denormalized so a TENANT_ADMIN's view scopes by one indexed column

    spend_micros  BIGINT      NOT NULL,       -- SUM(cost_usd) this window, in micros (millionths), like the ratelimit path
    request_count BIGINT      NOT NULL,

    -- Resolved OFFLINE by the topological sweep (min-wins over the ragged chain, byte-identical to
    -- LimitClamp). NULL = uncapped at every level → no bar, never a fabricated 0%.
    effective_budget_micros BIGINT,

    -- spend ÷ effective, computed by the job and stored so it is directly sortable/filterable. NULL when
    -- uncapped (effective is null/0) — the query + index sort these NULLS LAST so uncapped rows never top
    -- "most used". (A plain column, not a generated one: portable across the test H2-in-PG-mode and Postgres.)
    utilization   DOUBLE PRECISION,

    as_of         TIMESTAMPTZ NOT NULL,       -- when the job last wrote this row ("as of HH:MM"); disambiguates
                                              -- "no row = no activity" (as_of present elsewhere) from "job hasn't run"

    PRIMARY KEY (entity_type, entity_id, window_start)
);

-- The ops view is "for one entity type, this window, ranked by utilization / spend / over-budget", so every
-- index leads with (entity_type, window_start). utilization DESC NULLS LAST matches "ORDER BY utilization
-- DESC NULLS LAST" for an index scan (Postgres DESC defaults to NULLS FIRST — declared explicitly here so
-- uncapped rows sort to the bottom, and so the index actually serves the real query).
CREATE INDEX idx_rollup_util   ON budget_rollup (entity_type, window_start, utilization DESC NULLS LAST);
CREATE INDEX idx_rollup_spend  ON budget_rollup (entity_type, window_start, spend_micros DESC);
-- TENANT_ADMIN-scoped: the same rankings within one org (org_id is server-injected, never client-supplied).
CREATE INDEX idx_rollup_org    ON budget_rollup (org_id, entity_type, window_start, utilization DESC NULLS LAST);
-- The job rebuilds one window per run (DELETE this window + re-INSERT); this serves that delete and the
-- later usage-events purge (aggregates survive raw-row deletion), without the composite indexes covering it.
CREATE INDEX idx_rollup_window ON budget_rollup (window_start);
