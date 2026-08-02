-- ALL COUNTERS, ONE OPERATION: reserve across every rule counter a request touches, all or
-- nothing. CHECK-THEN-APPLY inside one atomic script: nothing is written until every counter is
-- known to have room, so there is no partial state to roll back and no interleaving to defend
-- against - Redis runs the whole script single-threaded. If any counter lacks room the script
-- writes NOTHING (not even a lazy refill or a TTL refresh) and returns WHICH counter ran out;
-- the caller ignores that answer for now. It is the flip that starts listening.
--
-- Two counter shapes ride in one call:
--   'tb'   = a token-bucket hash {tokens, ts} - the REQUESTS/TOKENS rule counters, replicating
--            token_bucket_acquire.lua exactly (lazy refill, %.6f string storage) so the stored
--            values stay byte-identical to what the per-counter path produced;
--   'cost' = a plain-string micros counter - the COST rule counters (limit_rule_cost.lua's
--            shape), now with the rule's budget as its check capacity.
--
-- KEYS[i]  = the i-th rule counter key
-- ARGV[1]  = now_ms
-- then 5 args per key, base = 1 + (i-1)*5:
-- ARGV[base+1] = type      ('tb' | 'cost')
-- ARGV[base+2] = amount    (tb: tokens to consume; cost: micros to add)
-- ARGV[base+3] = capacity  (tb: bucket capacity; cost: the rule's budget micros)
-- ARGV[base+4] = aux       (tb: refill_per_ms; cost: unused, 0)
-- ARGV[base+5] = ttl_ms
-- returns 0 when everything reserved; the 1-based index of the FIRST counter that lacked room
-- when nothing was (all-or-nothing: one refusal reserves none).
local now = tonumber(ARGV[1])
local n = #KEYS
local newTokens = {}
local newTs = {}

-- phase 1: CHECK - compute every counter's post-reserve state, write none of it
for i = 1, n do
  local base = 1 + (i - 1) * 5
  local kind = ARGV[base + 1]
  local amount = tonumber(ARGV[base + 2])
  local capacity = tonumber(ARGV[base + 3])
  if kind == 'tb' then
    local refill = tonumber(ARGV[base + 4])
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
    if tokens < amount then
      return i                            -- ran out - nothing was written, nothing to undo
    end
    newTokens[i] = tokens - amount
    newTs[i] = ts
  else
    local held = tonumber(redis.call('GET', KEYS[i]))
    if held == nil then
      held = 0
    end
    if held + amount > capacity then
      return i                            -- ran out - nothing was written, nothing to undo
    end
  end
end

-- phase 2: APPLY - every counter has room, so every write below is safe
for i = 1, n do
  local base = 1 + (i - 1) * 5
  local kind = ARGV[base + 1]
  local amount = tonumber(ARGV[base + 2])
  local ttl = tonumber(ARGV[base + 5])
  if kind == 'tb' then
    redis.call('HSET', KEYS[i], 'tokens', string.format('%.6f', newTokens[i]),
               'ts', string.format('%d', newTs[i]))
  else
    redis.call('INCRBY', KEYS[i], amount)
  end
  redis.call('PEXPIRE', KEYS[i], ttl)
end
return 0
