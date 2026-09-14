-- Establish a tag's budget epoch, ONLY where none exists (budget recovery design 4.1).
--
-- Called by exactly two writers, each after PostgreSQL has recorded the generation as trusted:
-- the one-time installation (adopting the counters found) and the new-tag path (a tag with no
-- trust row has never had a cost counter reserved under the fence). It never replaces an epoch:
-- an existing one is either this generation's (a racing replica won) or evidence the caller must
-- not overwrite. The run_id is read here, inside the call, so it names the process that holds the
-- epoch rather than one observed earlier.
--
-- KEYS[1] = {tag}:budget:epoch
-- KEYS[2] = {tag}:budget:counters
-- ARGV[1] = generation
-- ARGV[2..] = counter keys to adopt into the set (installation only)
-- returns 1 when this call created the epoch, 0 when one already existed (nothing written)
if redis.call('EXISTS', KEYS[1]) == 1 then
  return 0
end
local runId = string.match(redis.call('INFO', 'server'), 'run_id:(%x+)')
redis.call('HSET', KEYS[1], 'generation', ARGV[1], 'seq', '0', 'redis_run_id', runId)
for i = 2, #ARGV do
  redis.call('SADD', KEYS[2], ARGV[i])
end
return 1
