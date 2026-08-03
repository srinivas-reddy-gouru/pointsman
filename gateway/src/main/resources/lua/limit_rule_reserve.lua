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
-- PRECEDENCE, stated rather than emergent: REFUSED > DEGRADE > WAIT > RESERVED. A crossed block
-- refuses whatever else crossed (degrade cannot rescue a blocked request). A crossed degrade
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
-- Two counter shapes ride in one call:
--   'tb'   = a token-bucket hash {tokens, ts} - the REQUESTS/TOKENS rule counters, replicating
--            token_bucket_acquire.lua exactly (lazy refill, %.6f string storage) so the stored
--            values stay byte-identical to what the per-counter path produced;
--   'cost' = a plain-string micros counter - the COST rule counters (limit_rule_cost.lua's
--            shape), with the rule's budget as its check capacity.
--
-- KEYS[i]  = the i-th rule counter key
-- ARGV[1]  = now_ms
-- then 7 args per key, base = 1 + (i-1)*7:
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
-- returns, by outcome (precedence: REFUSED > DEGRADE > WAIT > RESERVED):
--   REFUSED:  {firstFail, rpm, tpm, budget}                - current values; nothing written
--   DEGRADE:  {0, rpm, tpm, budget, 0, 0, degradeIdx}      - current values; nothing written;
--             degradeIdx is the FIRST crossed degrade counter in walk order (root-first) - the
--             outermost rule supplies the target where several cross. The engine re-enters the
--             decision as that counter's named substitute.
--   WAIT:     {0, rpm, tpm, budget, waitMs, waitIdx, 0}    - current values; nothing written;
--             the engine holds waitMs (bounded) and re-attempts fresh. waitMs is the MAX
--             time-to-room across short throttle counters, waitIdx its 1-based index.
--   RESERVED: {0, rpm, tpm, budget, 0, 0, 0, warned...}    - post-reserve values; elements 8+
--             are the 1-based indexes of counting-only counters this request crossed.
--   Warn counters count nothing on REFUSED, DEGRADE or WAIT - a request that did not proceed
--   counts nowhere, exactly as before.
local now = tonumber(ARGV[1])
local n = #KEYS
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
  else
    local held = tonumber(redis.call('GET', KEYS[i]))
    if held == nil then
      held = 0
    end
    if not counts then
      tighten(current, metric, capacity - held)
    end
    if held + amount > capacity then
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
        tighten(post, metric, capacity - held - amount)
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
for i = 1, n do
  local base = 1 + (i - 1) * 7
  local kind = ARGV[base + 1]
  local amount = tonumber(ARGV[base + 3])
  local ttl = tonumber(ARGV[base + 6])
  if kind == 'tb' then
    redis.call('HSET', KEYS[i], 'tokens', string.format('%.6f', newTokens[i]),
               'ts', string.format('%d', newTs[i]))
  else
    redis.call('INCRBY', KEYS[i], amount)
  end
  redis.call('PEXPIRE', KEYS[i], ttl)
end
local out = { 0, post.rpm, post.tpm, post.budget, 0, 0, 0 }
for i = 1, #warned do
  out[7 + i] = warned[i]
end
return out
