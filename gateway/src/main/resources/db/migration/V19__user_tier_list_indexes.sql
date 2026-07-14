-- ─────────────────────────────────────────────────────────────────────────────
-- V19 — Slice 1b: composite indexes for the Users tier of the scale-ready drill.
--
-- Same story as V18 (apps/keys): the scoped page query is "users of parent X, ordered, paginated"
-- and "keys of user Y, ordered, paginated". The V1 single-column parent indexes (idx_users_app,
-- idx_users_org, idx_api_keys_user) serve the WHERE filter, but the ORDER BY fell back to a full-
-- partition Seq Scan + top-N heapsort — O(children) per page. The 100k-child probe (100k+ users
-- under one app and one org, 100k+ keys under one user) proves these composites turn the ordered
-- page into an Index Scan (Backward for DESC), no sort, O(page). (parent_id, <sort>) leftmost-prefix
-- also covers the plain WHERE parent_id = ? filter, so the V1 single-column indexes remain only for
-- the invalidation fan-out; ordered reads use these. Sort columns the API offers (created_at, email)
-- are exactly the ones indexed here.
-- ─────────────────────────────────────────────────────────────────────────────

-- Users under an app / an org, ordered by created_at (default) or email.
CREATE INDEX idx_users_app_created ON users (app_id, created_at);
CREATE INDEX idx_users_org_created ON users (org_id, created_at);
CREATE INDEX idx_users_app_email   ON users (app_id, email);
CREATE INDEX idx_users_org_email   ON users (org_id, email);

-- A user's attributed keys (the drill leaf), ordered by created_at.
CREATE INDEX idx_api_keys_user_created ON api_keys (user_id, created_at);

-- An app's STANDALONE (user-less) keys, ordered by created_at. Slice 1b splits the app-keys leaf:
-- attributed keys live under their user, the "Standalone keys" affordance shows only user_id IS NULL.
-- A plain (app_id, created_at) scan would have to walk past every attributed key to find the few
-- standalone ones in created_at order — a filesort-equivalent at scale. This PARTIAL index holds
-- only the standalone rows, so the ordered page is O(page) even under 100k attributed keys.
CREATE INDEX idx_api_keys_app_standalone_created ON api_keys (app_id, created_at) WHERE user_id IS NULL;
