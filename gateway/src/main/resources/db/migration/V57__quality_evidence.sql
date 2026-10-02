-- Quality-guarded routing (docs/project/design/quality-guarded-routing.md): evidence, validators, evaluation epochs
-- and versioned policies. ADDITIVE ONLY: no existing table, column, reward event or posterior is read, changed or
-- migrated. Legacy blended reward state is deliberately NOT imported - a weighted pseudocount is not a quality
-- sample. With pointsman.quality.enabled=false (the default) nothing writes to these tables.
--
-- Column types mirror the JPA entities (QualityEvent, QualityValidator, QualityEpoch, QualityPolicyVersion) so
-- ddl-auto: validate keeps booting; TEXT for enums and strings, TIMESTAMPTZ for instants.

-- Raw quality assessments: append-only. Identity = (org, source, source identity, external id, revision); a
-- correction is a new revision, never an edit. No prompt, answer or rubric text: evidence_ref is an opaque,
-- length-bounded reference.
CREATE TABLE quality_events (
    id                    UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    org_id                UUID NOT NULL,
    source                TEXT NOT NULL,
    source_identity       TEXT NOT NULL,
    external_id           TEXT NOT NULL,
    revision              BIGINT NOT NULL,
    decision_id           TEXT NOT NULL,
    served_model          TEXT NOT NULL,
    profile_id            TEXT,
    policy_version        BIGINT,
    serving_key           TEXT NOT NULL,
    evidence_key          TEXT NOT NULL,
    rubric_id             TEXT NOT NULL,
    rubric_version        TEXT NOT NULL,
    outcome               TEXT NOT NULL,
    severe                BOOLEAN NOT NULL DEFAULT FALSE,
    status                TEXT NOT NULL,
    lane                  TEXT NOT NULL,
    inclusion_probability DOUBLE PRECISION,
    evidence_ref          TEXT,
    payload_hash          TEXT NOT NULL,
    observed_at           TIMESTAMPTZ NOT NULL,
    ingested_at           TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_quality_events_identity UNIQUE (org_id, source, source_identity, external_id, revision),
    CONSTRAINT quality_events_source_check
        CHECK (source IN ('TRUSTED_VALIDATOR', 'REVIEWED_GOLD', 'JUDGE_PROXY', 'VOLUNTARY')),
    CONSTRAINT quality_events_outcome_check CHECK (outcome IN ('SUCCESS', 'FAILURE', 'UNKNOWN')),
    CONSTRAINT quality_events_status_check CHECK (status IN ('OBSERVED', 'UNKNOWN', 'SUPERSEDED')),
    CONSTRAINT quality_events_lane_check CHECK (lane IN ('AUDIT', 'INVESTIGATION', 'VOLUNTARY', 'NONE')),
    CONSTRAINT quality_events_revision_check CHECK (revision >= 0),
    CONSTRAINT quality_events_severe_failure CHECK (NOT severe OR outcome = 'FAILURE'),
    CONSTRAINT quality_events_inclusion_check
        CHECK (inclusion_probability IS NULL OR (inclusion_probability > 0 AND inclusion_probability <= 1)),
    CONSTRAINT quality_events_ref_bound CHECK (evidence_ref IS NULL OR length(evidence_ref) <= 2048)
);
CREATE INDEX idx_quality_events_key ON quality_events (org_id, evidence_key);
CREATE INDEX idx_quality_events_decision ON quality_events (org_id, decision_id);
CREATE INDEX idx_quality_events_profile ON quality_events (profile_id, ingested_at DESC);

-- Registered TRUSTED identities: one API key per organization, an explicit rubric list.
CREATE TABLE quality_validators (
    id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    org_id       UUID NOT NULL,
    key_id       UUID NOT NULL,
    name         TEXT NOT NULL,
    rubrics      TEXT NOT NULL,
    gold_allowed BOOLEAN NOT NULL DEFAULT FALSE,
    active       BOOLEAN NOT NULL DEFAULT TRUE,
    created_at   TIMESTAMPTZ NOT NULL,
    created_by   TEXT NOT NULL,
    CONSTRAINT uq_quality_validators_key UNIQUE (org_id, key_id),
    CONSTRAINT quality_validators_rubrics_nonempty CHECK (length(rubrics) > 0)
);
CREATE INDEX idx_quality_validators_key ON quality_validators (key_id);

-- Evaluation epochs: a frozen spec, at most one sealed batch, one immutable result. Never deleted.
CREATE TABLE quality_epochs (
    id                     UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    profile_id             TEXT NOT NULL,
    spec                   TEXT NOT NULL,
    spec_sha256            TEXT NOT NULL,
    corpus_sha256          TEXT NOT NULL,
    illustrative           BOOLEAN NOT NULL,
    respecified_after_look BOOLEAN NOT NULL,
    prior_looks            INTEGER NOT NULL,
    status                 TEXT NOT NULL,
    batch_sha256           TEXT,
    result                 TEXT,
    result_status          TEXT,
    registered_at          TIMESTAMPTZ NOT NULL,
    registered_by          TEXT NOT NULL,
    adjudicated_at         TIMESTAMPTZ,
    adjudicated_by         TEXT,
    CONSTRAINT uq_quality_epochs_spec UNIQUE (spec_sha256),
    CONSTRAINT quality_epochs_status_check CHECK (status IN ('REGISTERED', 'ADJUDICATED')),
    CONSTRAINT quality_epochs_adjudicated_complete
        CHECK (status <> 'ADJUDICATED' OR (batch_sha256 IS NOT NULL AND result IS NOT NULL AND adjudicated_at IS NOT NULL))
);
CREATE INDEX idx_quality_epochs_profile ON quality_epochs (profile_id, corpus_sha256);

-- Versioned quality policies. Exactly one ACTIVE row (partial unique index); every version stays readable.
CREATE TABLE quality_policy_versions (
    version         BIGINT PRIMARY KEY,
    document        TEXT NOT NULL,
    document_sha256 TEXT NOT NULL,
    status          TEXT NOT NULL,
    expires_at      TIMESTAMPTZ NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL,
    created_by      TEXT NOT NULL,
    reason          TEXT NOT NULL,
    rollback_of     BIGINT,
    CONSTRAINT quality_policy_versions_status_check CHECK (status IN ('ACTIVE', 'SUPERSEDED')),
    CONSTRAINT quality_policy_versions_positive CHECK (version > 0)
);
CREATE INDEX idx_quality_policy_status ON quality_policy_versions (status);
CREATE UNIQUE INDEX uq_quality_policy_one_active ON quality_policy_versions ((status)) WHERE status = 'ACTIVE';
