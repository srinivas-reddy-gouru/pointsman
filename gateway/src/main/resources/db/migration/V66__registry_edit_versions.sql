-- Additive edit concurrency; existing rows start at revision 0.
ALTER TABLE models ADD COLUMN edit_version BIGINT NOT NULL DEFAULT 0;
ALTER TABLE providers ADD COLUMN edit_version BIGINT NOT NULL DEFAULT 0;
