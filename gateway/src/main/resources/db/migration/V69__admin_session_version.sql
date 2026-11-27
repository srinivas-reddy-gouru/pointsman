-- A committed account change invalidates previously authenticated sessions on every replica.
-- Optimistic locking also prevents a concurrent reset/deactivation from silently overwriting another.
ALTER TABLE admin_accounts ADD COLUMN session_version BIGINT NOT NULL DEFAULT 0;
