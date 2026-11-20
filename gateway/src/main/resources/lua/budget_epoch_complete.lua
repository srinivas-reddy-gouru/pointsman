-- Activation step A4: make a tag's epoch admit traffic, after PostgreSQL has durably recorded ACTIVE (budget recovery
-- design, "Phase 1 correction: epoch activation protocol"). Idempotent, and safe for any replica to run.
--
-- Sets active = 1 only when the epoch's generation and activation_id match the ACTIVE row the caller read. A phase-1
-- epoch written before activation ids existed carries neither field; it is completed only when the caller's ACTIVE row
-- has no activation id either (V55's backfill of an installed epoch).
--
-- KEYS[1] = {tag}:budget:epoch
-- ARGV[1] = generation (from the ACTIVE row)
-- ARGV[2] = activation_id (from the ACTIVE row), or '-' for a legacy row with none
-- returns 1 when the epoch is active after this call, 0 when it does not match (nothing written), -1 when missing
local epoch = redis.call('HMGET', KEYS[1], 'generation', 'activation_id', 'active')
if not epoch[1] then
  return -1
end
if epoch[1] ~= ARGV[1] then
  return 0
end
local id = epoch[2] or '-'
if id ~= ARGV[2] then
  return 0
end
if epoch[3] ~= '1' then
  redis.call('HSET', KEYS[1], 'active', '1')
end
return 1
