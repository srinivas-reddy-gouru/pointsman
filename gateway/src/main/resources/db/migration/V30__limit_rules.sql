-- ----------------------------------------------------------------------------
-- V30 - the limit rule takes shape (design.md Part 8, as since ruled).
--
-- NOTHING READS THIS TABLE. No resolution, no composition, no counters, no
-- enforcement - the shape exists and can be stored, and that is all. This is
-- what core.limit's clean-room package was reserved for.
--
-- applies_when and count_by are TEXT holding JSON, deliberately: the fast
-- suite runs H2 from the entity while Postgres runs this file, so an
-- engine-specific type (jsonb) would diverge exactly where the estate cannot
-- compare the two. Nothing queries INTO the structures - rules load whole
-- into a snapshot (the settings-table pattern) - so structured indexing buys
-- nothing. applies_when stores with SORTED keys (one rule, one spelling);
-- count_by keeps declared order (the partition order is configuration).
--
-- budget is NUMERIC(20,6): one column that holds a count of requests (14
-- integer digits) and an amount of money (6 decimals - the micro precision
-- the budget engine already uses) without losing either. The domain record
-- fixes scale 6 at construction and rejects anything finer, so what is
-- stored is exactly what was configured.
--
-- No index beyond the key: nothing reads, so nothing to optimise for; the
-- reader that arrives decides its own access shape.
-- ----------------------------------------------------------------------------

CREATE TABLE limit_rules (
    id                      UUID PRIMARY KEY,
    scope_id                UUID          NOT NULL,   -- where it attaches; composition later
    applies_when            TEXT          NOT NULL,   -- JSON object: attribute -> value, ALL must hold; {} = all traffic
    count_by                TEXT          NOT NULL,   -- JSON array of attribute names; [] = one shared counter
    amount                  TEXT          NOT NULL,   -- REQUESTS | TOKENS | INPUT_TOKENS | OUTPUT_TOKENS | COST
    budget                  NUMERIC(20,6) NOT NULL,   -- the ceiling
    window_kind             TEXT          NOT NULL,   -- ROLLING | CALENDAR
    window_count            INTEGER       NOT NULL,
    window_unit             TEXT          NOT NULL,   -- MINUTE | HOUR | DAY | WEEK | MONTH (unit, not seconds: a calendar month is not a duration)
    anchor_zone             TEXT,                     -- CALENDAR only: the timezone the calendar is read in
    anchor_reset_time       TEXT,                     -- CALENDAR only: time of day, ISO local time
    anchor_day              INTEGER,                  -- CALENDAR only: day of week/month, when the unit needs one
    action                  TEXT          NOT NULL,   -- WARN | THROTTLE | DEGRADE | BLOCK | HALT_SESSION (names only in this commit)
    action_applies_to       TEXT          NOT NULL,   -- what the action affects, from the closed attribute vocabulary
    action_duration_seconds BIGINT                    -- how long the action persists once tripped; never on WARN
);
