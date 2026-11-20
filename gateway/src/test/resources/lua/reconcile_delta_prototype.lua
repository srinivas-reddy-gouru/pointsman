-- RECONCILE DELTA, PROTOTYPE revision 5 (not wired into the gateway): apply one owed adjustment to one cost counter
-- at most once, with the invariant  MARKER PRESENT <=> VALUE APPLIED  at every boundary, including a lost reply.
--
-- IDENTITY IS THE OPERATION'S, NOT THE CALLER'S CONFIGURATION (review of revision 3, P1). Revision 3 placed the marker
-- in the bucket of "now / lifetime": a replay under a longer lifetime looked in a different bucket and applied the
-- same adjustment twice, and the supplied bucket keys were never checked against the number they claimed. Revision 4
-- fixes both: every identity parameter - the creation time, the bucket width and the lifetime - is FIXED WHEN THE
-- OPERATION IS CREATED and stored durably with it; every attempt passes the recorded values; a configuration change
-- applies to new operations only, and replicas with different settings replay each other's operations with the
-- operation's own values. The marker lives in the operation's CREATION bucket, so no later clock, lifetime or bucket
-- width moves it. The script derives the only marker key it will touch from KEYS[1] and the recorded parameters and
-- refuses a call whose KEYS[2] is anything else.
--
-- Revision 3's other properties are kept: everything validated before any write (now including the RESULTING balance,
-- so an accepted adjustment can never leave the counter outside the domain it validates against - review P2); both
-- write permissions probed on the exact keys; marker first, value second, marker removed if the value write fails;
-- no arithmetic on values beyond one exact addition inside +/-10^15 (both operands below 2^53, so the double is exact).
--
-- Revision 5 (fourth review, P1): AFTER THE FIRST MUTATION EVERY COMMAND IS GUARDED, READS INCLUDED. Revision 4 read
-- the bucket's PTTL with a bare redis.call after writing the marker; an ACL user denied PTTL got an error with the
-- marker in place and the value untouched, and the replay read "duplicate" for an adjustment that never happened -
-- the poisoned marker again, by another door. Now the TTL read happens BEFORE any write (a refusal there writes
-- nothing), the duplicate check precedes the prospective arithmetic (an applied 999,999,999,999,999 + 1 replayed as
-- result_out_of_domain instead of duplicate), and after SADD every call is a pcall whose failure removes the marker.
--
-- KEYS[1] = the cost counter (a plain-string micros value)
-- KEYS[2] = the operation's creation bucket:  <counter>:applied:<floor(created_ms / bucket_ms)>
-- KEYS[3] = the tag's epoch hash ({tag}:budget:epoch)
-- ARGV[1] = op id, ARGV[2] = delta micros (decimal string), ARGV[3] = expected generation,
-- ARGV[4] = the operation's recorded lifetime ms, ARGV[5] = its recorded creation time (server clock, ms),
-- ARGV[6] = its recorded bucket width ms
-- returns a status word; the caller records it durably:
--   applied | duplicate | too_late | created_in_future | bad_parameters | marker_key_mismatch | epoch_missing
--   | generation_mismatch | counter_missing | counter_wrongtype | marker_wrongtype | counter_not_integer
--   | delta_not_integer | counter_out_of_domain | delta_out_of_domain | result_out_of_domain
--   | apply_probe_failed:<err> | marker_probe_failed:<err> | marker_failed:<err> | expire_failed:<err>
--   | apply_failed:<err> | inconsistent:<err>
local counter, bucketKey, epoch = KEYS[1], KEYS[2], KEYS[3]
local opid, delta, gen = ARGV[1], ARGV[2], ARGV[3]
local lifetime, createdMs, bucketMs = tonumber(ARGV[4]), tonumber(ARGV[5]), tonumber(ARGV[6])
local LIFETIME_MAX_MS = 86400000
local DOMAIN = 1000000000000000          -- 10^15 micros: one billion dollars, and far below 2^53

-- ---- validation, nothing written ----
if lifetime == nil or createdMs == nil or bucketMs == nil or lifetime <= 0 or bucketMs <= 0
   or lifetime > LIFETIME_MAX_MS or bucketMs > LIFETIME_MAX_MS then return 'bad_parameters' end
if redis.call('EXISTS', epoch) == 0 then return 'epoch_missing' end
local liveGen = redis.call('HGET', epoch, 'generation')
if liveGen == false or liveGen ~= gen then return 'generation_mismatch' end

local t = redis.call('TIME')
local nowMs = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
if createdMs > nowMs + 60000 then return 'created_in_future' end     -- a clock the server does not recognise
if nowMs - createdMs > lifetime then return 'too_late' end          -- past the recorded horizon: never applied here
local bucket = math.floor(createdMs / bucketMs)
if bucketKey ~= counter .. ':applied:' .. bucket then return 'marker_key_mismatch' end

local ctype = redis.call('TYPE', counter)['ok']
if ctype == 'none' then return 'counter_missing' end
if ctype ~= 'string' then return 'counter_wrongtype' end
local btype = redis.call('TYPE', bucketKey)['ok']
if btype ~= 'none' and btype ~= 'set' then return 'marker_wrongtype' end

-- The numeric domain, on the decimal strings, as strict as Redis's own integer parser (no leading zeros, no "+").
local function parse(s)
  local digits = string.match(s, '^%-?(%d+)$')
  if digits == nil then return nil, nil end
  if #digits > 1 and string.sub(digits, 1, 1) == '0' then return nil, nil end
  if #digits > 16 then return false, nil end
  if #digits == 16 and digits > '1000000000000000' then return false, nil end
  return true, tonumber(s)
end
local current = redis.call('GET', counter)
local okC, cur = parse(current)
if okC == nil then return 'counter_not_integer' end
if okC == false then return 'counter_out_of_domain' end
local okD, d = parse(delta)
if okD == nil then return 'delta_not_integer' end
if okD == false then return 'delta_out_of_domain' end
if btype == 'set' and redis.call('SISMEMBER', bucketKey, opid) == 1 then return 'duplicate' end   -- before any prospective arithmetic
local result = cur + d                                              -- exact: both |operands| <= 10^15 < 2^53
if result > DOMAIN or result < -DOMAIN then return 'result_out_of_domain' end

-- ---- permission probes on the exact keys, still nothing changed: every command the mutation phase will run ----
local probeApply = redis.pcall('INCRBY', counter, 0)
if type(probeApply) == 'table' and probeApply.err then return 'apply_probe_failed:' .. probeApply.err end
local probeMark = redis.pcall('SREM', bucketKey, '__probe__')
if type(probeMark) == 'table' and probeMark.err then return 'marker_probe_failed:' .. probeMark.err end
local ttl = redis.pcall('PTTL', bucketKey)                         -- the read revision 4 did after the marker
if type(ttl) == 'table' and ttl.err then return 'ttl_probe_failed:' .. ttl.err end

-- ---- the marker, then the value ----
local mark = redis.pcall('SADD', bucketKey, opid)
if type(mark) == 'table' and mark.err then return 'marker_failed:' .. mark.err end
-- The bucket lives until the LAST operation created in it can no longer be replayed: bucket end plus that operation's
-- lifetime. Extended when a longer horizon arrives, never refreshed by traffic in later buckets (they have their own).
local bucketEnd = (bucket + 1) * bucketMs
local wanted = bucketEnd - nowMs + lifetime
if wanted < 1 then wanted = 1 end
-- From here on, every call is guarded and any failure removes the marker: MARKER PRESENT <=> VALUE APPLIED.
local function unmarkAnd(status)
  local unmark = redis.pcall('SREM', bucketKey, opid)
  if type(unmark) == 'table' and unmark.err then return 'inconsistent:' .. unmark.err end
  return status
end
if ttl < 0 or wanted > ttl then
  local exp = redis.pcall('PEXPIRE', bucketKey, wanted)
  if type(exp) == 'table' and exp.err then return unmarkAnd('expire_failed:' .. exp.err) end
end
local apply = redis.pcall('INCRBY', counter, delta)
if type(apply) == 'table' and apply.err then return unmarkAnd('apply_failed:' .. apply.err) end
return 'applied'
