-- Fixed window: a single key with the window bucket baked into the key name. INCR by cost, set the
-- EXPIRE on the first hit of the window, and roll the increment back if it put us over the limit — so a
-- denied request is not counted against the quota. Cheapest strategy; its known weakness is the 2x
-- boundary burst, which is why it is the coarse safety-net option, not the default.
--
-- KEYS[1] = rl:fw:<scope>:<model>:<type>:m<bucket>
-- ARGV[1] = limit
-- ARGV[2] = cost
-- ARGV[3] = ttl_ms  (window length)
-- returns 1 if allowed, 0 if denied
local limit = tonumber(ARGV[1])
local cost = tonumber(ARGV[2])
local ttl = tonumber(ARGV[3])

local count = redis.call('INCRBY', KEYS[1], cost)
if count == cost then
  redis.call('PEXPIRE', KEYS[1], ttl)   -- first hit in this window → set expiry
end
if count > limit then
  redis.call('DECRBY', KEYS[1], cost)   -- over limit → roll back (don't count the denied request)
  return -1
end
return limit - count                    -- remaining headroom (>= 0) when allowed, -1 when denied
