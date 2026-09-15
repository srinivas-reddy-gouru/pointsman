-- Activation step A2: write a tag's epoch INACTIVE for a claimed activation (budget recovery design, "Phase 1
-- correction: epoch activation protocol").
--
-- The caller has durably claimed activation in PostgreSQL (ACTIVATING, activation_id). The epoch written here admits
-- nothing (active = 0) until step A4, which runs only after PostgreSQL records ACTIVE. So an interruption anywhere
-- between here and A4 leaves an epoch that admitted no traffic, and a later claim may replace it safely.
--
-- Proceeds only when:
--   - no epoch exists;
--   - the epoch belongs to an OLDER generation (an attestation opened a newer one); or
--   - the epoch belongs to THIS generation and is inactive (an unfinished activation, taken over).
-- It never replaces an active epoch of this or a newer generation.
--
-- KEYS[1] = {tag}:budget:epoch
-- KEYS[2] = {tag}:budget:counters
-- ARGV[1] = generation
-- ARGV[2] = activation_id
-- ARGV[3..] = counter keys to adopt into the set (installation only)
-- returns 1 when written, 0 when refused (nothing written)
local epoch = redis.call('HMGET', KEYS[1], 'generation', 'active')
local generation = tonumber(ARGV[1])
if epoch[1] then
  local existing = tonumber(epoch[1])
  if existing > generation then
    return 0
  end
  if existing == generation and epoch[2] ~= '0' then
    return 0                                   -- active (or a legacy epoch with no flag): never replaced
  end
  if existing < generation then
    redis.call('DEL', KEYS[2])                 -- a newer generation starts only from explicit balances
  end
end
local runId = string.match(redis.call('INFO', 'server'), 'run_id:(%x+)')
redis.call('DEL', KEYS[1])
redis.call('HSET', KEYS[1], 'generation', ARGV[1], 'seq', '0', 'redis_run_id', runId,
           'activation_id', ARGV[2], 'active', '0')
for i = 3, #ARGV do
  redis.call('SADD', KEYS[2], ARGV[i])
end
return 1
