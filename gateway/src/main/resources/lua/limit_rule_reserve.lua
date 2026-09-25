-- ALL COUNTERS, ONE OPERATION: reserve across every rule counter a request touches, all or
-- nothing. CHECK-THEN-APPLY inside one atomic script: nothing is written until every GATING
-- counter is known to have room, so there is no partial state to roll back and no interleaving
-- to defend against - Redis runs the whole script single-threaded. If any gating counter lacks
-- room the script writes NOTHING (not even a lazy refill or a TTL refresh) and returns WHICH
-- counter ran out.
--
-- THE ENGINE READS THE ACTION: each counter carries a GATE flag drawn from its rule's action -
-- a FOUR-VALUED channel:
--   '1' BLOCK    - checked, can refuse;
--   '0' WARN     - never vetoes, never in the remaining; counts with everyone else in the apply
--                  phase (past its number it counts truthfully negative), crossings reported;
--   't' THROTTLE - checked and IN the remaining (it is the operative constraint - callers pacing
--                  to it avoid delays), but lacking room it does not refuse: it reports its
--                  TIME-TO-ROOM, derived from the counter's own refill, and the whole
--                  reservation aborts so the engine can hold and re-attempt FRESH;
--   'd' DEGRADE  - checked and IN the remaining (behaviour changes at its number: a cheaper
--                  model serves), but lacking room it reports THAT IT CROSSED - the engine
--                  re-enters the decision as the rule's named substitute. Nothing is written.
--                  A rule already spent (the one whose crossing caused this re-entry) rides as
--                  '0': it counts on, it fires never - the substitution IS its enforcement.
-- PRECEDENCE, stated rather than emergent: FENCED > REFUSED > DEGRADE > WAIT > RESERVED. A crossed
-- block refuses whatever else crossed (degrade cannot rescue a blocked request). A crossed degrade
-- outranks a short throttle: the degrade rule already redirected this traffic, and the
-- substitute's own re-entry evaluates the throttle afresh (an unqualified throttle counter is
-- the SAME counter there, so the wait still happens - for the substitute). Warn fires only on
-- traffic that actually proceeds.
-- The line is per counter, drawn here, because the check is where refusing, degrading, waiting
-- and counting part ways.
--
-- THE HEADERS TELL THE TRUTH: the check phase already computes every counter's state, so those
-- numbers are RETURNED rather than discarded - the TIGHTEST remaining per metric, over GATING
-- counters only: the headers report the constraint that will actually stop the caller, and a
-- warn will not. POST-reserve values when everything fit; CURRENT values when refused, because
-- a refusal reserves nothing and the honest number is the unconsumed one. -1 means no gating
-- counter of that metric rode this call.
--
-- THE FENCE (budget recovery design 4.1): a cost counter is read only inside a trusted epoch, so a
-- missing counter is never read as unspent - the Redis-loss re-grant this closes was a `held = 0`
-- here. A call carrying cost counters carries two extra KEYS on the same slot, the tag's epoch
-- hash and its counter set, and an ARGV tail: the expected generation, the durable watermark,
-- and one init value per rule key ('-' = none). It returns FENCED and writes nothing when the
-- epoch is missing, the server's run_id is not the epoch's (restart, failover, reload), the
-- generation differs, seq is behind the watermark, a gating cost counter is in the set but its
-- key is gone, or a gating cost counter is not in the set and no init value was supplied. A WARN
-- cost counter under a fence is advisory (D4): skipped, not applied, reported as a negative
-- index. A call with no cost counter carries no fence (D5: rolling limits may reset). A cost
-- counter in an unfenced call is a malformed call: no path reads a missing counter as zero.
--
-- Two counter shapes ride in one call:
--   'tb'   = a token-bucket hash {tokens, ts} - the REQUESTS/TOKENS rule counters, replicating
--            token_bucket_acquire.lua exactly (lazy refill, %.6f string storage) so the stored
--            values stay byte-identical to what the per-counter path produced;
--   'cost' = a plain-string micros counter - the COST rule counters (limit_rule_cost.lua's
--            shape), with the rule's budget as its check capacity.
--
-- KEYS[1..n]  = the rule counter keys
-- KEYS[n+1]   = {tag}:budget:epoch      (fenced calls only)
-- KEYS[n+2]   = {tag}:budget:counters   (fenced calls only)
-- ARGV[1]     = now_ms
-- then 7 args per rule key, base = 1 + (i-1)*7:
-- ARGV[base+1] = type      ('tb' | 'cost')
-- ARGV[base+2] = metric    ('rpm' | 'tpm' | 'budget')
-- ARGV[base+3] = amount    (tb: tokens to consume; cost: micros to add)
-- ARGV[base+4] = capacity  (tb: bucket capacity; cost: the rule's budget micros)
-- ARGV[base+5] = aux       (tb: refill_per_ms; cost: unused, 0)
-- ARGV[base+6] = ttl_ms
-- ARGV[base+7] = gate      ('1' = refuses - BLOCK; '0' = counts only - WARN; 't' = THROTTLE,
--                           reports its time-to-room instead of refusing ('t' arrives only on
--                           'tb' counters: a THROTTLE on a calendar cost rule is refused at
--                           construction; defensively, a 't' on a cost counter gates);
--                           'd' = DEGRADE, reports that it crossed - on both counter shapes,
--                           the calendar cost degrade being the flagship.)
-- then, fenced calls only:
-- ARGV[2+7n]   = expected generation
-- ARGV[3+7n]   = durable watermark (the epoch seq the caller knows was durably recorded)
-- ARGV[3+7n+i] = init micros for rule key i (an explicit balance, set even over an existing key),
--                'z' (zero only if the key does not exist - generation 1's implicit start), or '-'
-- returns, by outcome (precedence: FENCED > REFUSED > DEGRADE > WAIT > RESERVED):
--   FENCED:   {-1, reason, index, 0}                       - nothing written; reason 1 epoch
--             missing, 2 run_id, 3 generation, 4 counter lost, 5 seq, 6 uninitialized, 7 activating
--             (the epoch exists but its activation is not durably acknowledged - transient, never a
--             durable fence); index is the 1-based rule key for 4 and 6, and 1 for the tag-level reasons.
--   REFUSED:  {firstFail, rpm, tpm, budget}                - current values; nothing written
--   DEGRADE:  {0, rpm, tpm, budget, 0, 0, degradeIdx}      - current values; nothing written;
--             degradeIdx is the FIRST crossed degrade counter in walk order (root-first) - the
--             outermost rule supplies the target where several cross. The engine re-enters the
--             decision as that counter's named substitute.
--   WAIT:     {0, rpm, tpm, budget, waitMs, waitIdx, 0}    - current values; nothing written;
--             the engine holds waitMs (bounded) and re-attempts fresh. waitMs is the MAX
--             time-to-room across short throttle counters, waitIdx its 1-based index.
--   RESERVED: {0, rpm, tpm, budget, 0, 0, 0, warned...}    - post-reserve values; elements 8+
--             are the 1-based indexes of counting-only counters this request crossed, and the
--             NEGATIVE indexes of WARN cost counters a fence skipped.
--   Warn counters count nothing on REFUSED, DEGRADE or WAIT - a request that did not proceed
--   counts nowhere, exactly as before.
--   RESOLVED: {-2, 0, 0, 0}                               - the reservation's marker already exists
--             (a resolver tombstoned it, or it was applied before): nothing written, never a fence.
--
-- THE RESERVATION MARKER (design 6a, R2; v1 qualification Q02.04, 24 September 2026). A fenced call may
-- carry one more KEY on the tag's slot - {tag}:rsv:<request id> - and an ARGV suffix 'rsv', <ttl_ms>. The
-- apply phase then records, in the SAME atomic step, what it applied: a hash {state=held, gen, n, k1..kn =
-- the cost keys applied, a1..an = their amounts; state applying while the apply runs, see phase 2}. A reply lost after the script ran is therefore
-- resolvable: the marker says the hold exists and exactly what to give back (reservation_release.lua).
-- A marker that ALREADY exists refuses the call and writes nothing - so a reserve that executes late,
-- after a resolver concluded it never ran and left a tombstone, can never apply behind the resolver's back.
-- Only cost counters are recorded: token buckets refill (design 7).
local now = tonumber(ARGV[1])
local n = #KEYS
local fenced = false
local epochKey, setKey, generation, watermark
local markerKey, markerTtl
if #ARGV >= 2 and ARGV[#ARGV - 1] == 'rsv' then
  n = n - 3
  if n < 1 or #ARGV ~= 5 + 8 * n then
    return redis.error_reply('limit_rule_reserve: malformed marker call')
  end
  markerTtl = tonumber(ARGV[#ARGV])
  if markerTtl == nil or markerTtl < 1 then
    return redis.error_reply('limit_rule_reserve: malformed marker ttl')
  end
  fenced = true
  epochKey = KEYS[n + 1]
  setKey = KEYS[n + 2]
  markerKey = KEYS[n + 3]
  generation = ARGV[2 + 7 * n]
  watermark = tonumber(ARGV[3 + 7 * n])
  if redis.call('EXISTS', markerKey) == 1 then
    return { -2, 0, 0, 0 }
  end
elseif #ARGV ~= 1 + 7 * n then
  n = n - 2
  if n < 1 or #ARGV ~= 3 + 8 * n then
    return redis.error_reply('limit_rule_reserve: malformed call')
  end
  fenced = true
  epochKey = KEYS[n + 1]
  setKey = KEYS[n + 2]
  generation = ARGV[2 + 7 * n]
  watermark = tonumber(ARGV[3 + 7 * n])
end

local skipCost = {}     -- WARN cost counters a fence made advisory
local initFor = {}      -- non-member cost counters this call initializes
local held = {}         -- each cost counter's proven balance: a live member's value, or its init
local anyCost = false
for i = 1, n do
  if ARGV[1 + (i - 1) * 7 + 1] == 'cost' then
    anyCost = true
  end
end
if anyCost and not fenced then
  return redis.error_reply('limit_rule_reserve: cost counters require the budget fence')
end

-- phase 0: FENCE - prove every cost counter's balance before reading any of them
if anyCost then
  local epoch = redis.call('HMGET', epochKey, 'generation', 'seq', 'redis_run_id', 'active')
  local reason = 0
  if epoch[1] == false or epoch[3] == false then
    reason = 1                                   -- Redis lost or flushed
  elseif string.match(redis.call('INFO', 'server'), 'run_id:(%x+)') ~= epoch[3] then
    reason = 2                                   -- a new process lifetime
  elseif epoch[1] ~= generation then
    reason = 3                                   -- another generation's epoch
  elseif epoch[4] ~= '1' then
    reason = 7                                   -- activation not durably acknowledged: admits nothing (transient)
  elseif tonumber(epoch[2] or '0') < watermark then
    reason = 5                                   -- behind durable evidence (defence in depth)
  end
  for i = 1, n do
    local base = 1 + (i - 1) * 7
    if ARGV[base + 1] == 'cost' then
      local r = reason
      if r == 0 then
        local member = redis.call('SISMEMBER', setKey, KEYS[i]) == 1
        local value = redis.call('GET', KEYS[i])
        local init = ARGV[3 + 7 * n + i]
        if member and value == false then
          r = 4                                  -- one counter lost while the epoch survived
        elseif member then
          held[i] = tonumber(value)
        elseif init == '-' then
          r = 6                                  -- never initialized in this generation
        elseif init == 'z' then
          -- generation 1's implicit zero: true only for a counter that does not exist. An existing
          -- non-member predates the fence and was not adopted; overwriting it would re-grant.
          if value == false then
            held[i] = 0
            initFor[i] = '0'
          else
            r = 6
          end
        else
          held[i] = tonumber(init)
          initFor[i] = init
        end
      end
      if r ~= 0 then
        if ARGV[base + 7] ~= '0' then
          return { -1, r, (r == 4 or r == 6) and i or 1, 0 }
        end
        skipCost[i] = true
      end
    end
  end
end

local newTokens = {}
local newTs = {}
local firstFail = 0
local waitMax = 0
local waitIdx = 0
local degradeIdx = 0
local warned = {}
local current = { rpm = -1, tpm = -1, budget = -1 }   -- unconsumed state, the refusal's truth
local post = { rpm = -1, tpm = -1, budget = -1 }      -- post-reserve state, the success's truth

local function tighten(t, metric, value)
  if value < 0 then
    value = 0
  end
  if t[metric] < 0 or value < t[metric] then
    t[metric] = value
  end
end

-- phase 1: CHECK - compute every counter's state, write none of it. The scan is FULL (no early
-- return) so the remaining numbers cover every metric even when a counter refuses.
for i = 1, n do
  local base = 1 + (i - 1) * 7
  local kind = ARGV[base + 1]
  local metric = ARGV[base + 2]
  local amount = tonumber(ARGV[base + 3])
  local capacity = tonumber(ARGV[base + 4])
  local g = ARGV[base + 7]
  local counts = g == '0'                 -- WARN: never vetoes, never in the remaining
  if kind == 'tb' then
    local refill = tonumber(ARGV[base + 5])
    local state = redis.call('HMGET', KEYS[i], 'tokens', 'ts')
    local tokens = tonumber(state[1])
    local ts = tonumber(state[2])
    if tokens == nil then                 -- cold start: a brand-new bucket is full
      tokens = capacity
      ts = now
    else
      local elapsed = now - ts            -- lazy refill for the elapsed time since the last touch
      if elapsed > 0 then
        tokens = math.min(capacity, tokens + elapsed * refill)
        ts = now
      end
    end
    if not counts then
      tighten(current, metric, math.floor(tokens))
    end
    if tokens < amount then
      if counts then
        warned[#warned + 1] = i           -- crossed its number: counts on, truthfully negative
        newTokens[i] = tokens - amount
        newTs[i] = ts
      elseif g == 't' then
        local wait = math.ceil((amount - tokens) / refill)   -- the counter's own arithmetic
        if wait > waitMax then
          waitMax = wait
          waitIdx = i
        end
      elseif g == 'd' then
        if degradeIdx == 0 then
          degradeIdx = i                  -- crossed: the outermost (first in walk order) names the target
        end
      else
        if firstFail == 0 then
          firstFail = i                   -- ran out - nothing will be written, nothing to undo
        end
      end
    else
      newTokens[i] = tokens - amount
      newTs[i] = ts
      if not counts then
        tighten(post, metric, math.floor(tokens - amount))
      end
    end
  elseif not skipCost[i] then
    local h = held[i]                     -- proven by the fence: never a missing key read as zero
    if not counts then
      tighten(current, metric, capacity - h)
    end
    if h + amount > capacity then
      if counts then
        warned[#warned + 1] = i           -- crossed its number: the INCRBY still applies
      elseif g == 'd' then
        if degradeIdx == 0 then
          degradeIdx = i                  -- the flagship: over the calendar budget, fall cheaper
        end
      else
        if firstFail == 0 then
          firstFail = i                   -- ran out (a 't' cost counter cannot occur; it gates)
        end
      end
    else
      if not counts then
        tighten(post, metric, capacity - h - amount)
      end
    end
  end
end

if firstFail > 0 then
  return { firstFail, current.rpm, current.tpm, current.budget }   -- refusal outranks everything
end

if degradeIdx > 0 then
  -- DEGRADE: a degrade counter crossed. NOTHING is applied - the substitute re-enters the
  -- decision and does its own fresh reservation. Degrade outranks a short throttle: the rule
  -- already redirected this traffic, and the substitute's re-entry evaluates the wait afresh.
  return { 0, current.rpm, current.tpm, current.budget, 0, 0, degradeIdx }
end

if waitMax > 0 then
  -- WAIT: a throttle counter is short. NOTHING is applied - the engine holds (bounded) and
  -- re-attempts, and that fresh attempt decides; reserving here and resuming after the hold
  -- would quietly break the all-or-nothing this script exists for.
  return { 0, current.rpm, current.tpm, current.budget, waitMax, waitIdx, 0 }
end

-- phase 2: APPLY - every gating counter has room, so every write below is safe (a counting-only
-- counter past its number applies too: it counts, that is its whole job)
--
-- THE MARKER IS THE FIRST WRITE (v1 qualification Q02.14, 25 September 2026). Redis keeps what a script
-- already wrote when a later command errors - there is no rollback - so a command the store refuses part-way
-- (an ACL an operator narrowed) used to leave cost holds applied with no marker, and the resolver then read
-- "no marker" as "never applied" and the holds leaked. Now the marker is written first (state applying), each
-- cost counter is recorded in it immediately after its INCRBY - HSET on this key has already succeeded, so the
-- record cannot be the refused command - and the marker turns held only when everything ran. Whatever boundary
-- refuses, the marker states exactly the holds applied, and reservation_release.lua gives back exactly those.
-- An OOM refusal lands on the first write (later writes of a script that has written are allowed), so it
-- writes nothing.
local recordCost = false
if markerKey then
  for i = 1, n do
    if ARGV[1 + (i - 1) * 7 + 1] == 'cost' and not skipCost[i] then
      recordCost = true
    end
  end
end
if recordCost then
  redis.call('HSET', markerKey, 'state', 'applying', 'gen', generation, 'n', '0')
  redis.call('PEXPIRE', markerKey, markerTtl)
end
local appliedCost = false
local recorded = 0
for i = 1, n do
  local base = 1 + (i - 1) * 7
  local kind = ARGV[base + 1]
  local amount = tonumber(ARGV[base + 3])
  local ttl = tonumber(ARGV[base + 6])
  if kind == 'tb' then
    redis.call('HSET', KEYS[i], 'tokens', string.format('%.6f', newTokens[i]),
               'ts', string.format('%d', newTs[i]))
    redis.call('PEXPIRE', KEYS[i], ttl)
  elseif not skipCost[i] then
    if initFor[i] then
      redis.call('SET', KEYS[i], initFor[i])   -- the explicit starting balance, then membership
      redis.call('SADD', setKey, KEYS[i])
    end
    redis.call('INCRBY', KEYS[i], amount)
    if recordCost and kind == 'cost' then
      recorded = recorded + 1
      redis.call('HSET', markerKey, 'k' .. recorded, KEYS[i], 'a' .. recorded, ARGV[base + 3], 'n', tostring(recorded))
    end
    redis.call('PEXPIRE', KEYS[i], ttl)
    appliedCost = true
  end
end
if appliedCost then
  redis.call('HINCRBY', epochKey, 'seq', 1)
end
if recordCost then
  redis.call('HSET', markerKey, 'state', 'held')
end
local out = { 0, post.rpm, post.tpm, post.budget, 0, 0, 0 }
for i = 1, #warned do
  out[#out + 1] = warned[i]
end
for i = 1, n do
  if skipCost[i] then
    out[#out + 1] = -i
  end
end
return out
