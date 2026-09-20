-- RECONCILE DELTA (slice S4a): apply one owed adjustment to one cost counter at most once, with the invariant
-- MARKER PRESENT <=> VALUE APPLIED at every boundary, including a lost reply. Promoted from the revision-5 prototype
-- (test/resources/lua/reconcile_delta_prototype.lua, whose header records the history) with the live cost script's
-- protections (review of the S4 phase 0):
--   * the epoch's redis_run_id must be this process's, and its generation the operation's (a lost or replaced Redis
--     never receives an adjustment: `run_id_mismatch`, `generation_mismatch`);
--   * the counter must be a member of the tag's counters set ({tag}:budget:counters), the fence's own registry of
--     live counters (`counter_not_member`: a counter the fence does not know is not adjusted);
--   * the resulting balance must not be negative - REFUSED before any mutation (`result_negative`), never clamped;
--   * the epoch sequence advances once per applied adjustment, never for a duplicate; and the counter's expiry is
--     re-asserted to its ABSOLUTE horizon (the operation's recorded period end plus grace, ARGV[7]) - not extended,
--     not refreshed from "now", the same horizon the reserve script maintains per touch.
-- ORDER OF WRITES, and what each failure leaves: SADD marker -> PEXPIRE bucket NX -> HINCRBY seq -> PEXPIREAT counter
-- -> INCRBY value. Every command after the marker is a pcall whose failure REMOVES the marker; the value write is
-- LAST, so a failure anywhere before it leaves the value untouched (a sequence gap is possible - the seq only ever
-- grows, and the reserve's watermark check tolerates a larger seq - and is reported by the status). A reply lost
-- after the value write leaves marker, seq and value applied together: the replay reads `duplicate` and advances
-- nothing.
--
-- KEYS[1] = the cost counter (a plain-string micros value)
-- KEYS[2] = the operation's creation bucket:  <counter>:applied:<floor(created_ms / bucket_ms)>
-- KEYS[3] = the tag's epoch hash ({tag}:budget:epoch)
-- KEYS[4] = the tag's counters set ({tag}:budget:counters)
-- ARGV[1] = op id, ARGV[2] = delta micros (decimal string), ARGV[3] = expected generation,
-- ARGV[4] = the operation's recorded lifetime ms, ARGV[5] = its recorded creation time (server clock, ms),
-- ARGV[6] = its recorded bucket width ms, ARGV[7] = the counter's absolute expiry horizon (epoch ms)
-- returns a status word; the caller records it durably:
--   applied | duplicate | too_late | created_in_future | bad_parameters | marker_key_mismatch | epoch_missing
--   | run_id_mismatch | generation_mismatch | counter_not_member | counter_missing | counter_wrongtype
--   | marker_wrongtype | counter_not_integer | delta_not_integer | counter_out_of_domain | delta_out_of_domain
--   | result_out_of_domain | result_negative | counter_horizon_elapsed
--   | apply_probe_failed:<err> | marker_probe_failed:<err> | ttl_probe_failed:<err> | marker_failed:<err>
--   | expire_failed:<err> | seq_failed:<err> | horizon_failed:<err> | apply_failed:<err> | inconsistent:<err>
local counter, bucketKey, epoch, counters = KEYS[1], KEYS[2], KEYS[3], KEYS[4]
local opid, delta, gen = ARGV[1], ARGV[2], ARGV[3]
local lifetime, createdMs, bucketMs, horizon = tonumber(ARGV[4]), tonumber(ARGV[5]), tonumber(ARGV[6]), tonumber(ARGV[7])
local LIFETIME_MAX_MS = 86400000
local DOMAIN = 1000000000000000          -- 10^15 micros: one billion dollars, and far below 2^53

-- ---- validation, nothing written ----
if lifetime == nil or createdMs == nil or bucketMs == nil or horizon == nil or lifetime <= 0 or bucketMs <= 0
   or horizon <= 0 or lifetime > LIFETIME_MAX_MS or bucketMs > LIFETIME_MAX_MS then return 'bad_parameters' end
if redis.call('EXISTS', epoch) == 0 then return 'epoch_missing' end
local live = redis.call('HMGET', epoch, 'generation', 'redis_run_id')
if live[2] == false or string.match(redis.call('INFO', 'server'), 'run_id:(%x+)') ~= live[2] then return 'run_id_mismatch' end
if live[1] == false or live[1] ~= gen then return 'generation_mismatch' end
if redis.call('SISMEMBER', counters, counter) == 0 then return 'counter_not_member' end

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
-- An unexpired operation can target an expired accounting period (restore, retained keys,
-- or delayed settlement). PEXPIREAT in the past DELETES a key; INCRBY would then recreate
-- it with only delta, possibly negative and with no TTL. Refuse before either mutation.
if horizon <= nowMs then return 'counter_horizon_elapsed' end
local result = cur + d                                              -- exact: both |operands| <= 10^15 < 2^53
if result > DOMAIN or result < -DOMAIN then return 'result_out_of_domain' end
if result < 0 then return 'result_negative' end                    -- refused before any mutation; never clamped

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
-- The epoch sequence, once per applied adjustment (never for a duplicate: that returned above, writing nothing).
-- Before the value, so a failure here leaves the value untouched; a failure AFTER it (below) can leave a sequence
-- that advanced without a value, which the reserve's watermark check tolerates (the sequence only ever grows).
local seq = redis.pcall('HINCRBY', epoch, 'seq', 1)
if type(seq) == 'table' and seq.err then return unmarkAnd('seq_failed:' .. seq.err) end
-- The counter's ABSOLUTE expiry horizon, re-asserted (the reserve maintains the same horizon per touch): never
-- extended past it, never refreshed from now. A counter with no expiry gets the horizon; one past it dies with it.
local hz = redis.pcall('PEXPIREAT', counter, horizon)
if type(hz) == 'table' and hz.err then return unmarkAnd('horizon_failed:' .. hz.err) end
local apply = redis.pcall('INCRBY', counter, delta)
if type(apply) == 'table' and apply.err then return unmarkAnd('apply_failed:' .. apply.err) end
return 'applied'
