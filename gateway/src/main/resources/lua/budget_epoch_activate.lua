-- Activation step A2: write a tag's epoch INACTIVE for a claimed activation (budget recovery design, "Phase 1
-- correction: epoch activation protocol").
--
-- The caller has durably claimed activation in PostgreSQL (ACTIVATING, activation_id, activation_seq). The epoch
-- written here admits nothing (active = 0) until step A4, which runs only after PostgreSQL records ACTIVE. So an
-- interruption anywhere between here and A4 leaves an epoch that admitted no traffic, and a later claim may replace it.
--
-- THE FENCING TOKEN. activation_seq increases with every claim of a tag, under the same compare-and-set that makes
-- the claim. An activator whose lease expired while it paused may resume holding an older seq; this script refuses it,
-- atomically, from touching an inactive epoch written by a newer claim (review of 08a20a75: without it a stale
-- activator could overwrite its successor's epoch, and the successor's completion would then read as a loss).
--
-- Proceeds only when:
--   - no epoch exists;
--   - the epoch belongs to an OLDER generation (an attestation opened a newer one); or
--   - the epoch belongs to THIS generation, is inactive, and its claim is not newer than the caller's.
-- It never replaces an active epoch of this or a newer generation.
--
-- KEYS[1] = {tag}:budget:epoch
-- KEYS[2] = {tag}:budget:counters
-- ARGV[1] = generation
-- ARGV[2] = activation_id
-- ARGV[3] = activation_seq (the claim's fencing token)
-- ARGV[4..] = counter keys to adopt into the set (installation only)
-- returns  1 written;
--          0 refused: an active epoch of this generation, or an epoch of a newer generation (nothing written);
--         -1 refused: a newer claim owns this generation's inactive epoch - the caller's claim is stale (nothing written)
local epoch = redis.call('HMGET', KEYS[1], 'generation', 'active', 'activation_seq', 'activation_id')
local generation = tonumber(ARGV[1])
local seq = tonumber(ARGV[3])
if epoch[1] then
  local existing = tonumber(epoch[1])
  if existing > generation then
    return 0
  end
  if existing == generation then
    if epoch[2] ~= '0' then
      return 0                                 -- active (or a legacy epoch with no flag): never replaced
    end
    local owner = tonumber(epoch[3] or '0')
    if owner > seq or (owner == seq and epoch[4] ~= ARGV[2]) then
      return -1                                -- a newer claim owns this inactive epoch: the caller's claim is stale
    end
  end
  if existing < generation then
    redis.call('DEL', KEYS[2])                 -- a newer generation starts only from explicit balances
  end
end
local runId = string.match(redis.call('INFO', 'server'), 'run_id:(%x+)')
redis.call('DEL', KEYS[1])
redis.call('HSET', KEYS[1], 'generation', ARGV[1], 'seq', '0', 'redis_run_id', runId,
           'activation_seq', ARGV[3], 'activation_id', ARGV[2], 'active', '0')
for i = 4, #ARGV do
  redis.call('SADD', KEYS[2], ARGV[i])
end
return 1
