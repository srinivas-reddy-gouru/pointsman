-- Token bucket: refill + consume in ONE atomic script. Single key (a hash of {tokens, ts}) so it is
-- cluster-safe with no hash tag. A cold/first call starts the bucket FULL. The TTL is (re)set on every
-- call so an active bucket never expires under it; an idle bucket only lapses after it would have
-- refilled to full anyway (a fresh bucket starts full, so nothing is lost).
--
-- KEYS[1] = bucket key (rl:tb:<scope>:<model>:<type>)
-- ARGV[1] = capacity        (max tokens = burst)
-- ARGV[2] = refill_per_ms   (tokens added per millisecond; may be fractional)
-- ARGV[3] = now_ms          (caller's clock — scripts must be deterministic; never redis.call('TIME'))
-- ARGV[4] = cost            (tokens this request consumes)
-- ARGV[5] = ttl_ms          (key TTL = time to refill from empty to full)
-- returns 1 if allowed (cost consumed), else 0 (bucket left at its lazily-refilled state)
local capacity      = tonumber(ARGV[1])
local refill_per_ms = tonumber(ARGV[2])
local now           = tonumber(ARGV[3])
local cost          = tonumber(ARGV[4])
local ttl           = tonumber(ARGV[5])

local state = redis.call('HMGET', KEYS[1], 'tokens', 'ts')
local tokens = tonumber(state[1])
local ts = tonumber(state[2])

if tokens == nil then                 -- cold start: a brand-new bucket is full
  tokens = capacity
  ts = now
else
  local elapsed = now - ts            -- lazy refill for the elapsed time since the last touch
  if elapsed > 0 then
    tokens = math.min(capacity, tokens + elapsed * refill_per_ms)
    ts = now                          -- ts advances to now on refill
  end
end

local result = -1                     -- denied unless we can consume
if tokens >= cost then
  tokens = tokens - cost              -- consume in the SAME script as the refill
  result = math.floor(tokens)         -- remaining tokens after consume (>= 0)
end

-- store as strings (string.format) so the fractional token count round-trips exactly — passing a Lua
-- float straight to redis.call is unreliable.
redis.call('HSET', KEYS[1], 'tokens', string.format('%.6f', tokens), 'ts', string.format('%d', ts))
redis.call('PEXPIRE', KEYS[1], ttl)   -- refresh TTL so an active bucket never expires under it
return result                         -- remaining (>= 0) when allowed, -1 when denied
