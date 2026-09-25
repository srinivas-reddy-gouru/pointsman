-- GIVE BACK ONE RESERVATION, EXACTLY ONCE (design 6a, R2; v1 qualification Q02.04, 24 September 2026).
--
-- The reserve script records what it applied in the reservation's marker {tag}:rsv:<request id>
-- (limit_rule_reserve.lua). This script reads that marker - never the caller's idea of the amounts -
-- and answers with a status word the caller records:
--   released           the marker was 'held' (or 'applying': a reserve the store refused part-way, whose marker
--                      records exactly the holds it applied - Q02.14): every recorded cost counter was decremented by its recorded
--                      amount, the epoch seq bumped, the marker set 'released' (all-or-nothing: every check
--                      runs before the first write)
--   already_released   a previous call released it: nothing written (a repeat is harmless)
--   cancelled          RESOLVE mode only: no marker, inside the trusted unchanged epoch the reservation was
--                      judged in - the reserve never applied; a tombstone is written so a late-executing
--                      reserve refuses instead of applying (limit_rule_reserve.lua returns RESOLVED)
--   already_cancelled  a tombstone exists: nothing written
--   marker_missing     RELEASE mode: no marker (it expired, or the reserve wrote none); nothing written, the
--                      caller decides (absence is evidence only in RESOLVE mode, and only inside the epoch)
--   epoch_missing | run_id_mismatch | generation_mismatch
--                      the counter's process lifetime or generation changed: nothing written; recovery
--                      (attestation) owns the balance now
--   marker_key_mismatch | marker_unreadable | counter_missing | counter_not_integer | result_negative
--                      the marker and the counters disagree: nothing written, NEVER clamped; the caller
--                      preserves the work and fences the tag
--
-- KEYS[1] = {tag}:rsv:<request id>   KEYS[2] = {tag}:budget:epoch   KEYS[3] = {tag}:budget:counters
-- KEYS[4..] = the cost counter keys the caller believes the reservation touched (any order)
-- ARGV[1] = 'release' | 'resolve'   ARGV[2] = the generation the reservation was judged in
-- ARGV[3] = tombstone ttl ms (resolve mode)
local marker = KEYS[1]

local function epochCheck(expected)
  local epoch = redis.call('HMGET', KEYS[2], 'generation', 'redis_run_id')
  if epoch[1] == false or epoch[2] == false then return 'epoch_missing' end
  if string.match(redis.call('INFO', 'server'), 'run_id:(%x+)') ~= epoch[2] then return 'run_id_mismatch' end
  if epoch[1] ~= expected then return 'generation_mismatch' end
  return nil
end

local state = redis.call('HGET', marker, 'state')
if state == 'released' then return 'already_released' end
if state == 'cancelled' then return 'already_cancelled' end
if state == false then
  if ARGV[1] ~= 'resolve' then return 'marker_missing' end
  local bad = epochCheck(ARGV[2])
  if bad then return bad end
  local ttl = tonumber(ARGV[3])
  if ttl == nil or ttl < 1 then return redis.error_reply('reservation_release: malformed tombstone ttl') end
  redis.call('HSET', marker, 'state', 'cancelled', 'gen', ARGV[2])
  redis.call('PEXPIRE', marker, ttl)
  return 'cancelled'
end
if state ~= 'held' and state ~= 'applying' then return 'marker_unreadable' end

local bad = epochCheck(redis.call('HGET', marker, 'gen'))
if bad then return bad end
local n = tonumber(redis.call('HGET', marker, 'n'))
-- held: the caller names exactly the recorded counters; applying: the recorded ones are among those it names
if n == nil or n > #KEYS - 3 or (state == 'held' and n ~= #KEYS - 3) then return 'marker_key_mismatch' end
local given = {}
for i = 4, #KEYS do given[KEYS[i]] = true end
local keys, amounts = {}, {}
for j = 1, n do
  local k = redis.call('HGET', marker, 'k' .. j)
  local a = tonumber(redis.call('HGET', marker, 'a' .. j))
  if k == false or a == nil or not given[k] then return 'marker_key_mismatch' end
  if redis.call('SISMEMBER', KEYS[3], k) == 0 or redis.call('EXISTS', k) == 0 then return 'counter_missing' end
  local v = tonumber(redis.call('GET', k))
  if v == nil then return 'counter_not_integer' end
  if v - a < 0 then return 'result_negative' end
  keys[j] = k
  amounts[j] = a
end
for j = 1, n do
  redis.call('DECRBY', keys[j], amounts[j])
end
redis.call('HINCRBY', KEYS[2], 'seq', 1)
redis.call('HSET', marker, 'state', 'released')
return 'released'
