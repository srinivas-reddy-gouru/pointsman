-- ALL COUNTERS, ONE OPERATION: reserve across every rule counter a request touches, all or
-- nothing. CHECK-THEN-APPLY inside one atomic script: nothing is written until every counter is
-- known to have room, so there is no partial state to roll back and no interleaving to defend
-- against - Redis runs the whole script single-threaded. If any counter lacks room the script
-- writes NOTHING (not even a lazy refill or a TTL refresh) and returns WHICH counter ran out.
--
-- THE HEADERS TELL THE TRUTH: the check phase already computes every counter's state, so those
-- numbers are now RETURNED rather than discarded - the TIGHTEST remaining per metric (a client
-- needs the number that will actually stop them). POST-RESERVE values when everything fit;
-- CURRENT values when refused, because a refusal reserves nothing and the honest number is the
-- unconsumed one. -1 means no counter of that metric rode this call.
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
-- then 6 args per key, base = 1 + (i-1)*6:
-- ARGV[base+1] = type      ('tb' | 'cost')
-- ARGV[base+2] = metric    ('rpm' | 'tpm' | 'budget')
-- ARGV[base+3] = amount    (tb: tokens to consume; cost: micros to add)
-- ARGV[base+4] = capacity  (tb: bucket capacity; cost: the rule's budget micros)
-- ARGV[base+5] = aux       (tb: refill_per_ms; cost: unused, 0)
-- ARGV[base+6] = ttl_ms
-- returns {ranOut, rpmRemaining, tpmRemaining, budgetRemainingMicros}:
--   ranOut = 0 when everything reserved, else the 1-based index of the FIRST counter that
--   lacked room (all-or-nothing: one refusal reserves none).
local now = tonumber(ARGV[1])
local n = #KEYS
local newTokens = {}
local newTs = {}
local firstFail = 0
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
  local base = 1 + (i - 1) * 6
  local kind = ARGV[base + 1]
  local metric = ARGV[base + 2]
  local amount = tonumber(ARGV[base + 3])
  local capacity = tonumber(ARGV[base + 4])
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
    tighten(current, metric, math.floor(tokens))
    if tokens < amount then
      if firstFail == 0 then
        firstFail = i                     -- ran out - nothing will be written, nothing to undo
      end
    else
      newTokens[i] = tokens - amount
      newTs[i] = ts
      tighten(post, metric, math.floor(tokens - amount))
    end
  else
    local held = tonumber(redis.call('GET', KEYS[i]))
    if held == nil then
      held = 0
    end
    tighten(current, metric, capacity - held)
    if held + amount > capacity then
      if firstFail == 0 then
        firstFail = i                     -- ran out - nothing will be written, nothing to undo
      end
    else
      tighten(post, metric, capacity - held - amount)
    end
  end
end

if firstFail > 0 then
  return { firstFail, current.rpm, current.tpm, current.budget }
end

-- phase 2: APPLY - every counter has room, so every write below is safe
for i = 1, n do
  local base = 1 + (i - 1) * 6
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
return { 0, post.rpm, post.tpm, post.budget }
