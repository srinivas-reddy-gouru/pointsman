-- Replace a tag's budget epoch with a NEWER generation (operator attestation, budget recovery design 7 phase 1).
--
-- An attestation records a new generation in PostgreSQL first. The old epoch - from a lost process lifetime, or
-- the one whose counter went missing - would fence the new generation on its first reservation, so it is replaced
-- here, with its counter set: the new generation's counters start only from explicit attested balances. An epoch
-- at or beyond the new generation is never touched (a racing attestation or replica already installed it).
--
-- KEYS[1] = {tag}:budget:epoch
-- KEYS[2] = {tag}:budget:counters
-- ARGV[1] = the new generation
-- returns 1 when installed, 0 when an epoch at or beyond that generation already exists
local current = redis.call('HGET', KEYS[1], 'generation')
if current and tonumber(current) >= tonumber(ARGV[1]) then
  return 0
end
redis.call('DEL', KEYS[1], KEYS[2])
local runId = string.match(redis.call('INFO', 'server'), 'run_id:(%x+)')
redis.call('HSET', KEYS[1], 'generation', ARGV[1], 'seq', '0', 'redis_run_id', runId)
return 1
