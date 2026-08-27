-- routing_patterns RETIRED (the dead-patterns finding): two systems claimed to map model names
-- to providers and neither ran. The rows' patterns were compiled into every snapshot and counted
-- in the swap log, but the accessor had zero request-path consumers - requests resolve through
-- Gate-1 to a registry id and concreteRoute reads the row's provider column (the per-model
-- pattern path went with the routing-single-path hardening). The admin door now REFUSES writes
-- that set the field, with the reason; this drops the storage.
--
-- V29 precedent: audit what the column held before deleting it, so an operator who HAD set
-- patterns finds the record in the migration history rather than a silent disappearance.
DO $$
DECLARE
    n integer;
BEGIN
    SELECT count(*) INTO n FROM models
     WHERE routing_patterns IS NOT NULL AND cardinality(routing_patterns) > 0;
    IF n > 0 THEN
        RAISE NOTICE 'V41: dropping routing_patterns; % model row(s) had patterns set - they never ran (no consumer since the routing-single-path hardening)', n;
    END IF;
END $$;

ALTER TABLE models DROP COLUMN routing_patterns;
