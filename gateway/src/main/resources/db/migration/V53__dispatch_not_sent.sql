-- V53: a provider send proven not to have left the gateway is its own outcome.
--
-- Review of the budget-recovery design (revision 4, 14 September 2026): a typed connect-phase failure (the
-- connection was refused, the host unknown or unreachable) was recorded as UNKNOWN, the outcome that means "may
-- have been billed". Nothing reached the provider, so it carries no response, no usage and no billable exposure,
-- live or in recovery. A message that merely reads like a connection failure does not qualify; the gateway records
-- NOT_SENT only from a typed transport exception.
ALTER TABLE provider_dispatches DROP CONSTRAINT provider_dispatches_outcome_check;
ALTER TABLE provider_dispatches ADD CONSTRAINT provider_dispatches_outcome_check
    CHECK (outcome IN ('OBSERVED', 'ESTIMATED', 'ERROR_RESPONSE', 'UNKNOWN', 'NOT_SENT'));
ALTER TABLE provider_dispatches ADD CONSTRAINT provider_dispatches_not_sent_has_nothing
    CHECK (outcome <> 'NOT_SENT' OR (http_status IS NULL AND prompt_tokens IS NULL
                                     AND completion_tokens IS NULL AND cost_usd IS NULL));

COMMENT ON COLUMN provider_dispatches.outcome IS
    'OBSERVED | ESTIMATED | ERROR_RESPONSE | UNKNOWN (no answer observed; may still have been billed) | NOT_SENT (proven not to have left the gateway)';
