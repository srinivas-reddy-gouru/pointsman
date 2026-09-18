-- RECONCILE DELTA, PROTOTYPE (not wired into the gateway): apply one owed adjustment to one cost counter at most
-- once, with the invariant that NO error boundary leaves the operation recorded as complete while unapplied, and
-- none leaves it applied while unrecorded.
--
-- Redis scripts are atomic against other clients but do not roll back a command that already ran when a later
-- one fails. So the script VALIDATES every write before writing anything (types, integer parse, overflow, the
-- counter's presence, the generation), writes the value BEFORE the marker, and if the marker write still fails
-- (an ACL denial of SADD is the realistic case) it COMPENSATES the value in the same atomic execution and returns
-- the error - nothing else can observe the intermediate state. redis.pcall keeps every command failure in the
-- script's hands; nothing propagates as an uncaught error.
--
-- KEYS[1] = the cost counter (a plain-string micros value)
-- KEYS[2] = the counter's applied-operation set (same hash tag, same slot)
-- KEYS[3] = the tag's epoch hash ({tag}:budget:epoch)
-- ARGV[1] = op id, ARGV[2] = delta micros (integer), ARGV[3] = expected generation, ARGV[4] = marker ttl ms
-- returns a status word; the caller records it durably:
--   applied | duplicate | counter_missing | counter_wrongtype | counter_not_integer | overflow
--   | marker_wrongtype | generation_mismatch | epoch_missing | apply_failed:<err> | marker_failed:<err>
--   | compensation_failed:<err> (the one state the caller must fence on: value applied, marker absent)
local counter, applied, epoch = KEYS[1], KEYS[2], KEYS[3]
local opid, delta, gen, ttl = ARGV[1], ARGV[2], ARGV[3], ARGV[4]

if redis.call('EXISTS', epoch) == 0 then return 'epoch_missing' end
local liveGen = redis.call('HGET', epoch, 'generation')
if liveGen == false or liveGen ~= gen then return 'generation_mismatch' end

local ctype = redis.call('TYPE', counter)['ok']
if ctype == 'none' then return 'counter_missing' end          -- never "harmless expiry": the caller fences
if ctype ~= 'string' then return 'counter_wrongtype' end
local atype = redis.call('TYPE', applied)['ok']
if atype ~= 'none' and atype ~= 'set' then return 'marker_wrongtype' end

if atype == 'set' and redis.call('SISMEMBER', applied, opid) == 1 then return 'duplicate' end

local current = redis.call('GET', counter)
if not string.match(current, '^%-?%d+$') then return 'counter_not_integer' end
if not string.match(delta, '^%-?%d+$') then return 'delta_not_integer' end
-- Overflow: Lua numbers are doubles, so a decimal bound check cannot see the 64-bit edge (the prototype test showed
-- 9223372036854775800 + 100 rounding to the bound itself). The pre-check catches the gross cases; the exact
-- refusal is INCRBY's own, caught by pcall before anything is written and reported as 'overflow'.
local cur, d = tonumber(current), tonumber(delta)
if cur + d > 9223372036854775807 or cur + d < -9223372036854775808 then return 'overflow' end

local applyResult = redis.pcall('INCRBY', counter, delta)
if type(applyResult) == 'table' and applyResult.err then
  if string.find(applyResult.err, 'overflow') then return 'overflow' end
  return 'apply_failed:' .. applyResult.err
end

local markResult = redis.pcall('SADD', applied, opid)
if type(markResult) == 'table' and markResult.err then
  local undo = redis.pcall('INCRBY', counter, -d)
  if type(undo) == 'table' and undo.err then return 'compensation_failed:' .. undo.err end
  return 'marker_failed:' .. markResult.err
end
redis.pcall('PEXPIRE', applied, ttl)   -- best effort: an unexpired set only costs memory, never correctness
return 'applied'
