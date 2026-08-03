-- ALL COUNTERS, ONE OPERATION: reserve across every rule counter a request touches, all or
-- nothing. CHECK-THEN-APPLY inside one atomic script: nothing is written until every GATING
-- counter is known to have room, so there is no partial state to roll back and no interleaving
-- to defend against - Redis runs the whole script single-threaded. If any gating counter lacks
-- room the script writes NOTHING (not even a lazy refill or a TTL refresh) and returns WHICH
-- counter ran out.
--
-- THE ENGINE READS THE ACTION: each counter carries a GATE flag drawn from its rule's action.
-- A gating counter (BLOCK) is checked and can refuse; a counting-only counter (WARN) NEVER
-- vetoes and NEVER contributes to the remaining numbers - it counts with everyone else in the
-- apply phase (past its number it counts truthfully negative), and when the request crosses its
-- number the script reports the crossing back so the engine can emit. The line is per counter,
-- drawn here, because the check is where refusing and counting part ways.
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
-- ARGV[base+7] = gate      ('1' = refuses at its number - BLOCK; '0' = counts only - WARN)
-- returns {ranOut, rpmRemaining, tpmRemaining, budgetRemainingMicros, warned...}:
--   ranOut = 0 when everything reserved, else the 1-based index of the FIRST gating counter
--   that lacked room (all-or-nothing: one refusal reserves none - warn counters do not count a
--   refused request either, exactly as no counter ever counted one). On success, elements 5+
--   are the 1-based indexes of counting-only counters this request crossed.
local now = tonumber(ARGV[1])
local n = #KEYS
local newTokens = {}
local newTs = {}
local firstFail = 0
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
  local gate = ARGV[base + 7] == '1'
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
    if gate then
      tighten(current, metric, math.floor(tokens))
    end
    if tokens < amount then
      if gate then
        if firstFail == 0 then
          firstFail = i                   -- ran out - nothing will be written, nothing to undo
        end
      else
        warned[#warned + 1] = i           -- crossed its number: counts on, truthfully negative
        newTokens[i] = tokens - amount
        newTs[i] = ts
      end
    else
      newTokens[i] = tokens - amount
      newTs[i] = ts
      if gate then
        tighten(post, metric, math.floor(tokens - amount))
      end
    end
  else
    local held = tonumber(redis.call('GET', KEYS[i]))
    if held == nil then
      held = 0
    end
    if gate then
      tighten(current, metric, capacity - held)
    end
    if held + amount > capacity then
      if gate then
        if firstFail == 0 then
          firstFail = i                   -- ran out - nothing will be written, nothing to undo
        end
      else
        warned[#warned + 1] = i           -- crossed its number: the INCRBY still applies
      end
    else
      if gate then
        tighten(post, metric, capacity - held - amount)
      end
    end
  end
end

if firstFail > 0 then
  return { firstFail, current.rpm, current.tpm, current.budget }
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
local out = { 0, post.rpm, post.tpm, post.budget }
for i = 1, #warned do
  out[4 + i] = warned[i]
end
return out
