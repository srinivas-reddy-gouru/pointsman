-- A credential says whose it is (first of two: this records the fact, the next slice enforces it).
--
-- kind: PERSONAL | SERVICE | UNCLASSIFIED. Existing rows are stamped UNCLASSIFIED, deliberately
-- NOT service: service is a declaration somebody made, unclassified is the honest record that
-- nobody was asked. Stamping them service would destroy that distinction and leave the surface
-- unable to show what still needs classifying. Unclassified enforces exactly as service.
--
-- owner_account_id: set for PERSONAL keys only - the admin_accounts row this credential's
-- authority is bounded by. A plain UUID column, not a foreign key, matching the D3 flat-fetch
-- posture of the other identity pointers on this table: the coming enforcement slice fails
-- CLOSED on a missing owner row, which an FK cascade would preempt.

ALTER TABLE api_keys ADD COLUMN kind TEXT;
UPDATE api_keys SET kind = 'UNCLASSIFIED';
ALTER TABLE api_keys ALTER COLUMN kind SET NOT NULL;

ALTER TABLE api_keys ADD COLUMN owner_account_id UUID;
