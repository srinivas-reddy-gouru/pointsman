-- R3: the per-component reward breakdown joins the decision log — OPE and debugging can see
-- WHY a reward was what it was (docs/project/research/bandit-routing-research.md §R3, acceptance 7).
ALTER TABLE decision_log ADD COLUMN reward_components TEXT;
