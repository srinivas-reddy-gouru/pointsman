-- Review finding 8.21. V11 constrained allow_policy to the enum and nothing else, so a row with
-- allow_policy = 'EXPLICIT' and an empty (or NULL) allowed_models was storable by any writer that
-- skipped the admin door, and the tree's composition read such a row as contributing nothing -
-- the whole catalog, where the column path retains nothing and denies everything. AllowPolicy's
-- contract is "empty is empty, never infinite"; the schema now says so on all four tables.
--
-- No existing row can violate this: the door has refused an empty EXPLICIT since REQ-S2-04, and
-- the composition backstop would have reported a disagreement. The constraint stops the next
-- writer, whatever door it uses.
ALTER TABLE organizations ADD CONSTRAINT chk_org_explicit_nonempty
    CHECK (allow_policy <> 'EXPLICIT' OR (allowed_models IS NOT NULL AND cardinality(allowed_models) > 0));
ALTER TABLE apps ADD CONSTRAINT chk_app_explicit_nonempty
    CHECK (allow_policy <> 'EXPLICIT' OR (allowed_models IS NOT NULL AND cardinality(allowed_models) > 0));
ALTER TABLE users ADD CONSTRAINT chk_user_explicit_nonempty
    CHECK (allow_policy <> 'EXPLICIT' OR (allowed_models IS NOT NULL AND cardinality(allowed_models) > 0));
ALTER TABLE api_keys ADD CONSTRAINT chk_key_explicit_nonempty
    CHECK (allow_policy <> 'EXPLICIT' OR (allowed_models IS NOT NULL AND cardinality(allowed_models) > 0));
