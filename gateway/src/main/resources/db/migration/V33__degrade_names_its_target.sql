-- DEGRADE FALLS TO A NAMED MODEL: the rule carries its own target. Required for DEGRADE and
-- refused for every other action AT CONSTRUCTION (the action-duration discipline) - the column
-- itself is nullable because every non-degrade rule stores nothing here. The rule names the
-- target rather than deriving it from the registry's error-fallback ladder: the registry says
-- what to try when a model ERRORS, this rule says what this tenant gets when they OVERSPEND -
-- two ladders, two owners' questions.
alter table limit_rules add column degrade_to text;
