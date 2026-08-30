-- The key format breaks clean (docs/project/design/platform/design.md 4.4): every key issued before this
-- migration is VOID. The old format cut the display prefix from the secret itself, carried no
-- environment marker, no checksum, and hashed without a server pepper - none of which can be
-- fixed for an already-issued secret. There are no customer keys, so no coexistence machinery:
-- old rows are deleted rather than left as unverifiable clutter whose prefixes still leak
-- secret bytes into every list that shows them.
--
-- Rules pinned to a specific credential (applies_when names one) go with their credentials -
-- a rule governing a void key governs nothing. Scope-wide per-credential rules
-- (count_by = ["credential"] with no pinned credential) survive: they apply to keys not yet
-- issued.

DELETE FROM limit_rules WHERE applies_when LIKE '%"credential"%';
DELETE FROM api_keys;
