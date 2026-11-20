-- V67 decision_log feedback revision (closure batch F4, 18 Oct 2026).
-- feedback_score is the CALLER's rating of the decision as the gateway accepted it - never a statement that the
-- learner applied it (the learner keeps its own receipt). Until now the projection carried no order: a delayed retry of
-- an older rating, or an older withdrawal, overwrote a newer revision, and a same-revision conflict changed the row.
-- From V67 one conditional UPDATE applies an operation only when its revision is above the stored one; a withdrawal
-- is a tombstone (feedback_state 'withdrawn', feedback_score NULL) that keeps its revision; feedback_operation is the
-- canonical identity of the operation that set the row, so a same-revision retry is told apart from a conflict.
-- Existing rows: feedback_revision, feedback_state and feedback_operation stay NULL. NULL means recorded before
-- revisions were kept, or never rated; no historical revision is invented, and the first revisioned operation
-- supersedes such a value.
ALTER TABLE decision_log ADD COLUMN feedback_revision BIGINT;
ALTER TABLE decision_log ADD COLUMN feedback_state TEXT;
ALTER TABLE decision_log ADD COLUMN feedback_operation TEXT;
ALTER TABLE decision_log ADD CONSTRAINT decision_log_feedback_state_chk
    CHECK (feedback_state IS NULL OR feedback_state IN ('rated', 'withdrawn'));
ALTER TABLE decision_log ADD CONSTRAINT decision_log_feedback_revision_chk
    CHECK ((feedback_revision IS NULL AND feedback_state IS NULL AND feedback_operation IS NULL)
        OR (feedback_revision >= 0 AND feedback_state IS NOT NULL AND feedback_operation IS NOT NULL));
