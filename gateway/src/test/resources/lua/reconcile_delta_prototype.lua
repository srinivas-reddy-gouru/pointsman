-- RECONCILE DELTA, PROTOTYPE revision 3 (not wired into the gateway): apply one owed adjustment to one cost counter
-- at most once, with the invariant  MARKER PRESENT <=> VALUE APPLIED  at every boundary, including a lost reply.
--
-- Revision 2 wrote the value first and "compensated" it with Lua arithmetic when the marker write failed; review
-- showed the arithmetic loses integers above 2^53 (a residual +1/-1 after -9007199254740993) and that a lost reply
-- after a failed compensation leaves an applied, unmarked value nobody can detect. Revision 3 removes numeric
-- compensation altogether:
--   1. everything is VALIDATED before any write: epoch and generation, the operation's age, the numeric DOMAIN of the
--      counter value and the delta (|x| <= 10^15 micros, checked on the decimal strings, so the sum is exact in both
--      64-bit integers and Lua doubles), the types of every key, and the duplicate check across the current and the
--      previous time bucket;
--   2. the two write permissions are PROBED with neutral commands on the exact keys (INCRBY 0, SREM of a member that
--      does not exist), so an ACL split between the two writes is found before either happens;
--   3. the MARKER is written first, into the current time bucket (a set whose expiry is set ONCE, at creation, to
--      twice the lifetime, so old buckets die on their own whatever the traffic); then the VALUE. If the value write
--      still fails, the marker is REMOVED (SREM, just probed) - no arithmetic anywhere.
-- A reply lost after 'applied' replays as 'duplicate'; a reply lost after any refusal replays as a fresh apply,
-- because every refusal leaves nothing written. The single residual state - INCRBY failing after its own probe
-- succeeded, AND SREM failing after its probe succeeded, in the same execution - returns 'inconsistent:<err>' and the
-- caller fences the tag; it has no realistic cause on a single Redis.
--
-- KEYS[1] = the cost counter (a plain-string micros value)
-- KEYS[2] = the CURRENT marker bucket:  <counter>:applied:<bucket>      (same hash tag: same slot in Cluster)
-- KEYS[3] = the PREVIOUS marker bucket: <counter>:applied:<bucket - 1>
-- KEYS[4] = the tag's epoch hash ({tag}:budget:epoch)
-- ARGV[1] = op id, ARGV[2] = delta micros (decimal string), ARGV[3] = expected generation,
-- ARGV[4] = lifetime ms (the deduplication horizon), ARGV[5] = the operation's creation time, server clock, ms,
-- ARGV[6] = the bucket number the caller computed from server TIME (verified here)
-- returns a status word; the caller records it durably:
--   applied | duplicate | too_late | bucket_mismatch | epoch_missing | generation_mismatch
--   | counter_missing | counter_wrongtype | marker_wrongtype | counter_not_integer | delta_not_integer
--   | counter_out_of_domain | delta_out_of_domain | apply_probe_failed:<err> | marker_probe_failed:<err>
--   | marker_failed:<err> | expire_failed:<err> | apply_failed:<err> | inconsistent:<err>
local counter, bucketNow, bucketPrev, epoch = KEYS[1], KEYS[2], KEYS[3], KEYS[4]
local opid, delta, gen, lifetime, createdMs, callerBucket = ARGV[1], ARGV[2], ARGV[3], tonumber(ARGV[4]), tonumber(ARGV[5]), tonumber(ARGV[6])

-- ---- validation, nothing written ----
if redis.call('EXISTS', epoch) == 0 then return 'epoch_missing' end
local liveGen = redis.call('HGET', epoch, 'generation')
if liveGen == false or liveGen ~= gen then return 'generation_mismatch' end

local t = redis.call('TIME')
local nowMs = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
if nowMs - createdMs > lifetime then return 'too_late' end        -- past the horizon: never applied by the script
local bucket = math.floor(nowMs / lifetime)
if callerBucket ~= bucket then return 'bucket_mismatch' end       -- the caller's TIME view crossed a boundary: recompute

local ctype = redis.call('TYPE', counter)['ok']
if ctype == 'none' then return 'counter_missing' end               -- never "harmless expiry": the caller fences
if ctype ~= 'string' then return 'counter_wrongtype' end
for _, k in ipairs({bucketNow, bucketPrev}) do
  local ktype = redis.call('TYPE', k)['ok']
  if ktype ~= 'none' and ktype ~= 'set' then return 'marker_wrongtype' end
end

-- The numeric domain, on the decimal strings, as strict as Redis's own integer parser (no leading zeros, no "+"):
-- an optional minus, digits, and a magnitude of at most 10^15.
local function inDomain(s)
  local sign, digits = string.match(s, '^(%-?)(%d+)$')
  if digits == nil then return nil end
  if #digits > 1 and string.sub(digits, 1, 1) == '0' then return nil end
  if #digits < 16 then return true end
  if #digits > 16 then return false end
  return digits <= '1000000000000000'
end
local current = redis.call('GET', counter)
local okCounter = inDomain(current)
if okCounter == nil then return 'counter_not_integer' end
if okCounter == false then return 'counter_out_of_domain' end
local okDelta = inDomain(delta)
if okDelta == nil then return 'delta_not_integer' end
if okDelta == false then return 'delta_out_of_domain' end

if redis.call('SISMEMBER', bucketNow, opid) == 1 or redis.call('SISMEMBER', bucketPrev, opid) == 1 then
  return 'duplicate'
end

-- ---- permission probes on the exact keys, still nothing changed ----
local probeApply = redis.pcall('INCRBY', counter, 0)
if type(probeApply) == 'table' and probeApply.err then return 'apply_probe_failed:' .. probeApply.err end
local probeMark = redis.pcall('SREM', bucketNow, '__probe__')
if type(probeMark) == 'table' and probeMark.err then return 'marker_probe_failed:' .. probeMark.err end

-- ---- the marker, then the value ----
local mark = redis.pcall('SADD', bucketNow, opid)
if type(mark) == 'table' and mark.err then return 'marker_failed:' .. mark.err end
local exp = redis.pcall('PEXPIRE', bucketNow, lifetime * 2, 'NX')   -- once, at the bucket's creation; never refreshed
if type(exp) == 'table' and exp.err then
  redis.pcall('SREM', bucketNow, opid)
  return 'expire_failed:' .. exp.err
end
local apply = redis.pcall('INCRBY', counter, delta)
if type(apply) == 'table' and apply.err then
  local unmark = redis.pcall('SREM', bucketNow, opid)
  if type(unmark) == 'table' and unmark.err then return 'inconsistent:' .. unmark.err end
  return 'apply_failed:' .. apply.err
end
return 'applied'
