-- The rule cost counter: micros spent within ONE calendar bucket, the bucket id baked into the
-- key name. INCRBY the delta (reserve = +estimate; reconcile = actual - estimate, may be
-- negative) and (re)set the expiry every touch - the TTL is recomputed by the caller as
-- period-remaining plus grace, so refreshing keeps it honest and old buckets die on their own
-- rather than accumulating forever.
--
-- NEVER CLAMPED (v1 qualification Q02.14, 24 September 2026). A delta that would take the counter
-- below zero means the counter already holds less than the reservation being given back: spend it
-- should carry is missing, so the balance cannot be trusted. That used to be clamped to 0 silently;
-- it is now REFUSED before any write (-2) and the caller fences the tag, like reconcile_delta.lua's
-- result_negative. The script is atomic, so checking before writing composes with nothing.
--
-- FENCED (budget recovery design 4.1): a settlement adjusts a counter only inside the generation
-- and the Redis process lifetime that reserved it, and only while the counter still exists. It
-- never re-creates a lost counter from its delta - that would turn "lost" into "the delta is the
-- whole balance". A fenced settlement's effect arrives through recovery instead (design 4.4, 4.5).
--
-- KEYS[1] = {tag}:limitrule:<ruleId>...:<bucketId>
-- KEYS[2] = {tag}:budget:epoch
-- KEYS[3] = {tag}:budget:counters
-- ARGV[1] = delta micros
-- ARGV[2] = ttl_ms  (time left in the period + grace)
-- ARGV[3] = the generation the reservation was made in
-- returns the new balance, -1 when fenced (nothing written), or -2 when the result would be
-- negative (nothing written)
local epoch = redis.call('HMGET', KEYS[2], 'generation', 'redis_run_id')
if epoch[1] == false or epoch[2] == false then
  return -1
end
if string.match(redis.call('INFO', 'server'), 'run_id:(%x+)') ~= epoch[2] or epoch[1] ~= ARGV[3] then
  return -1
end
if redis.call('SISMEMBER', KEYS[3], KEYS[1]) == 0 or redis.call('EXISTS', KEYS[1]) == 0 then
  return -1
end
local current = tonumber(redis.call('GET', KEYS[1]))
if current == nil or current + tonumber(ARGV[1]) < 0 then
  return -2
end
local v = redis.call('INCRBY', KEYS[1], ARGV[1])
redis.call('PEXPIRE', KEYS[1], ARGV[2])
redis.call('HINCRBY', KEYS[2], 'seq', 1)
return v
