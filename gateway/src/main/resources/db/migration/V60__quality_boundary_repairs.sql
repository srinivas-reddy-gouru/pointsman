-- Quality-guarded routing, review-10 boundary repair (2026-10-02). ADDITIVE ONLY. With pointsman.quality.enabled=false
-- nothing writes here.

-- C3: the optimistic lock behind the ONE REGISTERED -> ADJUDICATED transition. Existing rows start at 0; nothing about
-- their recorded verdicts changes.
ALTER TABLE quality_epochs ADD COLUMN version BIGINT NOT NULL DEFAULT 0;

-- C5: the pricing identity of an auxiliary attempt, captured when it is admitted. Its reservation was computed from
-- these rates and its settlement prices observed usage with the SAME rates, so a concurrent registry edit can change
-- neither. NULL = an attempt admitted before this migration (settled as before).
ALTER TABLE quality_aux_attempts ADD COLUMN priced_model TEXT;
ALTER TABLE quality_aux_attempts ADD COLUMN input_per_1k NUMERIC(18, 9);
ALTER TABLE quality_aux_attempts ADD COLUMN output_per_1k NUMERIC(18, 9);
