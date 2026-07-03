-- cache_hit_samples — the operational defense against silent semantic-cache failures: a bad hit
-- returns a wrong answer with a 200, and hit RATE looks best exactly when false positives are high.
-- A configurable fraction of hits (illg.cache.debug-sample-rate) lands here so an offline grader can
-- compute a false-positive rate (the cache_debug pattern; the async LLM-as-judge grader is v0.2).
--
-- CONTENT-FREE BY DEFAULT: prompt/response are populated only while illg.cache.debug-sample-content
-- is explicitly enabled for a debugging window — this table must not become a PII store.
-- Column types are reconciled against the CacheHitSample entity so ddl-auto: validate keeps booting.
CREATE TABLE cache_hit_samples (
    id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    occurred_at      TIMESTAMPTZ NOT NULL,
    tenant_id        TEXT,                       -- cache namespace scope (org id or "_anon")
    modality         TEXT,                       -- L2 matched modality; null on exact hits
    cache_id         TEXT,                       -- L1: composite key; L2: the answer-contract scope
    similarity       DOUBLE PRECISION,           -- 1.0 exact; cosine score for semantic
    threshold_at_hit DOUBLE PRECISION,           -- the live threshold when the hit served; null exact
    hit_type         TEXT NOT NULL,              -- exact | semantic
    model            TEXT,
    prompt           TEXT,                       -- ONLY under the content flag (default null)
    response         TEXT                        -- ONLY under the content flag (default null)
);

CREATE INDEX idx_cache_hit_samples_occurred ON cache_hit_samples (occurred_at);
CREATE INDEX idx_cache_hit_samples_type     ON cache_hit_samples (hit_type, occurred_at);
