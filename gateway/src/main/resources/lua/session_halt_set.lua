-- A SESSION HALT MARKER: a persisted refusal keyed to (credential, session), living exactly the
-- rule's action_duration. Idempotent: concurrent crossings both write the same marker.
-- KEYS[1] = the marker key (sessionhalt:<credential>:<session> - CREDENTIAL-SCOPED, because
--           callers choose their session values and two strangers can pick the same one)
-- ARGV[1] = ttl_ms (the rule's duration - required at construction, so never absent)
redis.call('SET', KEYS[1], '1', 'PX', tonumber(ARGV[1]))
return 1
