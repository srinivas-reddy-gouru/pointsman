-- ─────────────────────────────────────────────────────────────────────────────
-- V13 — Workspace memberships: the workspace-level half of the two-level role model.
--
-- Org level stays on admin_accounts.role (ADMIN / TENANT_ADMIN / VIEWER — unchanged).
-- This table grants a HUMAN (an admin_accounts row — the control-plane "user" who logs in)
-- an additional role INSIDE one workspace (an apps row):
--   WORKSPACE_ADMIN — manages that workspace's members, keys, and config. Never other workspaces.
--   MEMBER          — uses the workspace (create keys, view its logs). Never manages members.
--
-- NAMING NOTE (ruled in P1a): the FK target is admin_accounts, NOT the identity `users` table.
-- Control-plane "user" = the human who logs in = admin_accounts. The identity `users` rows are
-- credential-less data-plane scope entities (rate-limit/budget carriers) and can never hold a UI
-- role. The column is therefore named account_id — naming it user_id would perpetuate exactly the
-- users-vs-admin_accounts collision this note exists to prevent.
--
-- ON DELETE CASCADE (unlike V1's RESTRICT on key parents): a membership is a pure join row with
-- no children and no limits riding on it — deleting the account or the workspace makes the grant
-- meaningless, and there is nothing downstream to orphan. (V1 RESTRICTs because a key silently
-- losing its parent scope would lose the limits that come with it; no analogue here.)
-- ─────────────────────────────────────────────────────────────────────────────

CREATE TABLE workspace_memberships (
    id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    account_id     UUID NOT NULL REFERENCES admin_accounts(id) ON DELETE CASCADE,
    workspace_id   UUID NOT NULL REFERENCES apps(id) ON DELETE CASCADE,
    workspace_role TEXT NOT NULL,                     -- WORKSPACE_ADMIN | MEMBER
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (account_id, workspace_id)                 -- one role per human per workspace
);

-- The two read paths: "who is in workspace X" (member management, the scoping gate) and
-- "which workspaces does this human belong to" (login /me, the scoping gate's other direction).
CREATE INDEX idx_ws_memberships_workspace ON workspace_memberships(workspace_id);
CREATE INDEX idx_ws_memberships_account   ON workspace_memberships(account_id);
