-- decision_log.served_arm - the arm that ACTUALLY SERVED, filled by the reward update.
-- The R2 (action, propensity) pair stays the SAMPLER's and is never rewritten: action is the
-- strategy's pick with its logged propensity/posteriors, the coherent OPE coordinate. But when
-- a model-keyed rule (or a failure) eliminated the pick and the fallback ladder walked to a
-- sibling, the reward the row settles with was EARNED by that sibling - reading the action
-- column as "traffic share" then overstates the picked arm for the whole window a rule binds
-- (worked example: 76 rows say the favorite, 60 served, 16 were eliminated pre-dispatch).
-- served_arm records who earned the settled reward; null until a reward lands, equal to action
-- on the common path, different exactly when the ladder re-routed.
ALTER TABLE decision_log ADD COLUMN served_arm TEXT;
