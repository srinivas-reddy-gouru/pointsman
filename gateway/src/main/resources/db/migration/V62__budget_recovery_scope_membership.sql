-- ============================================================================
-- V62 - recovery boundary scope MEMBERSHIP (review 46, R46-1).
--
-- V61 decided "did this scope exist before the boundary?" by comparing scopes.created_at with boundary_at. Both come
-- from wall clocks (a scope's from whichever instance created it, possibly on a previous host), so a forward-dated or
-- equal timestamp, or a clock stepped backwards, could classify a tenant that already existed at the restore as new and
-- trust it at zero. The boundary now records WHICH scopes existed, in the same transaction that records the boundary:
-- membership is a fact about rows, not about clocks. A tag first seen without a trust row is held while any open
-- boundary lists its scope; a scope absent from every open boundary's membership was created after them.
--
-- membership_recorded: a boundary recorded before this migration (V61 code) has no membership; it holds EVERY
-- first-sight tag, the conservative reading, rather than trusting a timestamp.
-- ============================================================================

ALTER TABLE budget_recovery_boundary ADD COLUMN membership_recorded BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE budget_recovery_scope (
    boundary_id UUID NOT NULL REFERENCES budget_recovery_boundary (id),
    scope_id    UUID NOT NULL,
    PRIMARY KEY (boundary_id, scope_id)
);

CREATE INDEX idx_budget_recovery_scope_scope ON budget_recovery_scope (scope_id);

COMMENT ON TABLE budget_recovery_scope IS
    'The scopes that existed when a recovery boundary was recorded (same transaction): a first-sight tag whose scope is '
    'listed by an open boundary starts RECOVERING; clock-independent';
