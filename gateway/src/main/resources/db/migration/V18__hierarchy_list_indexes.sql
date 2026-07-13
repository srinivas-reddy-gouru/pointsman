-- ─────────────────────────────────────────────────────────────────────────────
-- V18 — Slice 1a: composite indexes for the scale-ready hierarchy drill.
--
-- The scoped page query is "children of parent X, ordered, paginated". The V1 single-column
-- parent indexes (idx_apps_org, idx_api_keys_app/org) serve the WHERE filter, but the ORDER BY
-- fell back to a full-partition Seq Scan + top-N heapsort — O(children) work on EVERY page,
-- independent of page number. The 100k-child probe (150k apps under one org, 150k keys under one
-- app) proved it: cost ~9700, a Parallel Seq Scan of the whole partition per page.
--
-- These composites make the ordered page an Index Scan (Backward for DESC), no sort, O(page):
-- the probe after showed cost ~63 and buffer reads bounded by (offset + limit), not partition size.
-- (org_id, <sort>) leftmost-prefix also covers the plain WHERE org_id = ? filter, so the V1
-- single-column indexes remain only for the invalidation fan-out projections; ordered reads use
-- these. Sort columns offered by the API (created_at, name) are exactly the ones indexed here —
-- a column with no index-backed order is not offered as a sort header.
-- ─────────────────────────────────────────────────────────────────────────────

-- Apps under an org, ordered by created_at (default) or name.
CREATE INDEX idx_apps_org_created ON apps (org_id, created_at);
CREATE INDEX idx_apps_org_name    ON apps (org_id, name);

-- Keys under an app (the drill leaf) and under an org, ordered by created_at.
CREATE INDEX idx_api_keys_app_created ON api_keys (app_id, created_at);
CREATE INDEX idx_api_keys_org_created ON api_keys (org_id, created_at);

-- The org roster is the one UNSCOPED list (ADMIN). It is "thousands" of rows, not millions, but
-- index its two sort columns for parity so the roster page is also index-ordered as tenants grow.
CREATE INDEX idx_organizations_created ON organizations (created_at);
CREATE INDEX idx_organizations_name    ON organizations (name);
