-- Quality-guarded routing S5: the audit lane and the operator-funded auxiliary account. ADDITIVE ONLY; nothing here
-- touches a tenant budget, usage ledger or reward table. With pointsman.quality.enabled=false nothing writes here.
-- Column types mirror QualityAuxAccount, QualityAuxAttempt, QualityAuditJob and QualityAuditDrop.

-- ONE row per operator account. Every reservation is a conditional UPDATE of this row, so limits are fleet-wide and
-- survive restarts. Micro-USD. unknown_micros is exposure never observed and never refunded until reconciled.
CREATE TABLE quality_aux_accounts (
    account_id      TEXT PRIMARY KEY,
    calls_used      BIGINT NOT NULL DEFAULT 0,
    spent_micros    BIGINT NOT NULL DEFAULT 0,
    reserved_micros BIGINT NOT NULL DEFAULT 0,
    unknown_micros  BIGINT NOT NULL DEFAULT 0,
    in_flight       INTEGER NOT NULL DEFAULT 0,
    updated_at      TIMESTAMPTZ NOT NULL,
    CONSTRAINT quality_aux_accounts_nonnegative CHECK (calls_used >= 0 AND spent_micros >= 0 AND reserved_micros >= 0
        AND unknown_micros >= 0 AND in_flight >= 0)
);

CREATE TABLE quality_aux_attempts (
    id              UUID PRIMARY KEY,
    account_id      TEXT NOT NULL,
    kind            TEXT NOT NULL,
    correlation     TEXT NOT NULL,
    state           TEXT NOT NULL,
    reserved_micros BIGINT NOT NULL,
    actual_micros   BIGINT,
    created_at      TIMESTAMPTZ NOT NULL,
    deadline_at     TIMESTAMPTZ NOT NULL,
    settled_at      TIMESTAMPTZ,
    note            TEXT,
    CONSTRAINT quality_aux_attempts_kind_check CHECK (kind IN ('JUDGE', 'AUDIT', 'CLASSIFIER', 'ALTERNATIVE', 'CASCADE')),
    CONSTRAINT quality_aux_attempts_state_check CHECK (state IN ('RESERVED', 'SETTLED', 'UNKNOWN', 'RELEASED')),
    CONSTRAINT quality_aux_attempts_amounts CHECK (reserved_micros >= 0 AND (actual_micros IS NULL OR actual_micros >= 0)),
    CONSTRAINT quality_aux_attempts_settled_cost CHECK (state <> 'SETTLED' OR actual_micros IS NOT NULL)
);
CREATE INDEX idx_quality_aux_attempts_state ON quality_aux_attempts (state, deadline_at);
CREATE INDEX idx_quality_aux_attempts_corr ON quality_aux_attempts (correlation);

-- Audit-lane selections, decided at serve time before any outcome exists. No content.
CREATE TABLE quality_audit_jobs (
    id                    UUID PRIMARY KEY,
    org_id                UUID NOT NULL,
    decision_id           TEXT NOT NULL,
    profile_id            TEXT NOT NULL,
    policy_version        BIGINT,
    served_model          TEXT NOT NULL,
    inclusion_probability DOUBLE PRECISION NOT NULL,
    status                TEXT NOT NULL,
    reason                TEXT,
    attempts              INTEGER NOT NULL DEFAULT 0,
    selected_at           TIMESTAMPTZ NOT NULL,
    updated_at            TIMESTAMPTZ NOT NULL,
    CONSTRAINT quality_audit_jobs_status_check
        CHECK (status IN ('SELECTED', 'ADMITTED', 'COMPLETED', 'UNGRADED', 'FAILED', 'EXPIRED')),
    CONSTRAINT quality_audit_jobs_probability CHECK (inclusion_probability > 0 AND inclusion_probability <= 1)
);
CREATE INDEX idx_quality_audit_window ON quality_audit_jobs (profile_id, selected_at);
CREATE INDEX idx_quality_audit_status ON quality_audit_jobs (status, selected_at);

-- Selections dropped under load, one row per profile-hour (bounded however heavy the overload).
CREATE TABLE quality_audit_drops (
    profile_id TEXT NOT NULL,
    hour_start TIMESTAMPTZ NOT NULL,
    dropped    BIGINT NOT NULL,
    PRIMARY KEY (profile_id, hour_start),
    CONSTRAINT quality_audit_drops_nonnegative CHECK (dropped >= 0)
);
