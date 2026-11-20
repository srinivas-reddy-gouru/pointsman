-- An operator fence's Redis half (Step 3, B2): stop every replica admitting against a tag's epoch NOW, whatever trust
-- it has cached. PostgreSQL records FENCED first (so no activation can re-complete the epoch); then this marks the epoch
-- inactive, which the reserve script refuses atomically (reason ACTIVATING -> the engine re-reads the durable row,
-- finds it FENCED and refuses). Settlement adjustments of the same generation still apply (reconcile_delta does not
-- read 'active'), so in-flight requests keep the counter converging. Only the generation the caller fenced is touched:
-- a newer generation's epoch (an attestation that won a race) is left alone.
--
-- KEYS[1] = {tag}:budget:epoch
-- ARGV[1] = the fenced generation
-- returns 1 when the epoch is inactive after this call, 0 when its generation differs (nothing written), -1 when missing
local generation = redis.call('HGET', KEYS[1], 'generation')
if not generation then
  return -1
end
if generation ~= ARGV[1] then
  return 0
end
redis.call('HSET', KEYS[1], 'active', '0')
return 1
