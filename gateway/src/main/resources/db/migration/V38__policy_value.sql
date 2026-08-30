-- ----------------------------------------------------------------------------
-- V38 - a policy value attaches to the tree (Arc B; design.md Part 6, one
-- operator only).
--
-- NOTHING READS THIS TABLE. The four-level EffectiveAllowSetCalculator keeps
-- deciding what serves. This is storage plus a write door plus a preview;
-- Arc D moves the data plane onto it, behind its own shadow.
--
-- One composition operator ships: INTERSECT, which is what the allow-list
-- needs. The Part 6 vocabulary (MIN_POSITIVE, MAX, UNION, STRONGEST, OR_TRUE,
-- PLATFORM_ONLY, UNDECIDED) is the destination, not this table's problem: the
-- operator lives in code, keyed by the policy key, so a new operator is a new
-- enum constant and never a migration.
--
-- The subject dimension, as ruled in docs/project/design/platform/identity-ruling.md:
--   SCOPE      subject_id NULL     applies to everyone at (and below) the scope
--   PRINCIPAL  subject_id = principals.id
--   CREDENTIAL subject_id = api_keys.id
-- subject_id carries NO foreign key ON PURPOSE, and that is the hazard the
-- one-id-space pin exists for: one column, two referents, so a constraint
-- cannot name its table. The write door validates the referenced row exists;
-- the pin (a live-Postgres test) walks stored ids against both tables so a
-- third writer that bypasses the door is caught by the estate rather than by
-- a query silently returning nothing.
--
-- value is TEXT holding JSON, the V30 decision inherited for the V30 reasons:
-- the fast suite runs H2 from the entity while Postgres runs this file, and an
-- engine-specific type (jsonb) would diverge exactly where the estate cannot
-- compare. For allowed_models it stores a SORTED array of model names - one
-- set, one spelling. Nothing queries INTO it.
--
-- Uniqueness is (scope, subject, key) - one value per subject per key per
-- scope; an edit is delete-then-create, which preserves the audit trail's
-- honesty the same way grants' revoke-then-grant does. SCOPE rows carry NULL
-- subject_id, and Postgres treats NULLs as distinct in a plain unique index,
-- so the SCOPE half is a partial index (the V24 pattern: PG index plus app
-- enforcement both; H2 runs ddl-auto and never sees this SQL).
-- ----------------------------------------------------------------------------

CREATE TABLE policy_value (
    id            UUID        PRIMARY KEY,
    scope_id      UUID        NOT NULL REFERENCES scopes (id),
    subject_kind  TEXT        NOT NULL,   -- SCOPE | PRINCIPAL | CREDENTIAL
    subject_id    UUID,                   -- NULL iff subject_kind = SCOPE; no FK, see header
    key           TEXT        NOT NULL,   -- closed vocabulary in code; unknown keys refused at the door and at load
    value         TEXT        NOT NULL,   -- JSON; for allowed_models a sorted array of model names
    created_at    TIMESTAMPTZ NOT NULL,
    created_by    UUID,                   -- the acting principal, for the audit trail

    CONSTRAINT policy_value_subject_kind
        CHECK (subject_kind IN ('SCOPE', 'PRINCIPAL', 'CREDENTIAL')),
    -- a SCOPE row names nobody; a subject row must name somebody
    CONSTRAINT policy_value_subject_id_presence
        CHECK ((subject_kind = 'SCOPE') = (subject_id IS NULL))
);

CREATE UNIQUE INDEX uq_policy_value_scope_key
    ON policy_value (scope_id, key)
    WHERE subject_kind = 'SCOPE';

CREATE UNIQUE INDEX uq_policy_value_subject_key
    ON policy_value (scope_id, subject_kind, subject_id, key)
    WHERE subject_id IS NOT NULL;

-- The preview reads a path's rows scope by scope; this is that access shape.
CREATE INDEX idx_policy_value_scope ON policy_value (scope_id);
