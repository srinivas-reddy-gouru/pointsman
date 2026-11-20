-- THE COLUMNS GO. The limit columns the rules were projected FROM are dropped: since the flip
-- the rules decide admission, since V31+dual-write the rows have carried the same numbers, and
-- since the first half of this seam nothing read these columns at all. The rule rows in
-- limit_rules are now the ONLY representation of a configured limit, written directly by the
-- admin path.
--
-- CONCURRENCY_LIMIT DELIBERATELY STAYS, on every table that has it. It is a gauge of the
-- present - live slots held - not a count over a window, so it has NO RULE FORM by the keying
-- arc's ruling. A later reader tempted to "finish the job" by dropping it would be deleting the
-- enforcement itself, not a projection source.

ALTER TABLE organizations DROP COLUMN rpm_limit;
ALTER TABLE organizations DROP COLUMN tpm_limit;
ALTER TABLE organizations DROP COLUMN max_budget;
ALTER TABLE organizations DROP COLUMN budget_window;

ALTER TABLE apps DROP COLUMN rpm_limit;
ALTER TABLE apps DROP COLUMN tpm_limit;
ALTER TABLE apps DROP COLUMN max_budget;
ALTER TABLE apps DROP COLUMN budget_window;

ALTER TABLE users DROP COLUMN rpm_limit;
ALTER TABLE users DROP COLUMN tpm_limit;
ALTER TABLE users DROP COLUMN max_budget;
ALTER TABLE users DROP COLUMN budget_window;

ALTER TABLE api_keys DROP COLUMN rpm_limit;
ALTER TABLE api_keys DROP COLUMN tpm_limit;
ALTER TABLE api_keys DROP COLUMN max_budget;
