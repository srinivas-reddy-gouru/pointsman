-- Sliding window (two-key weighted blend). Estimates the rolling count as
--   prev_count * (1 - elapsed_fraction) + current_count
-- and admits cost only if estimate + cost <= limit. The two keys (current + previous window) are
-- hash-tagged by the high-cardinality scope id ({sw:<scope>}...) so they co-locate on one Cluster slot.
--
-- KEYS[1] = current window counter   {sw:<scope>}:<model>:<type>:<win>
-- KEYS[2] = previous window counter  {sw:<scope>}:<model>:<type>:<win-1>
-- ARGV[1] = limit
-- ARGV[2] = cost
-- ARGV[3] = elapsed_fraction  (0..1 — fraction of the current window elapsed)
-- ARGV[4] = ttl_ms            (~2 windows, so the previous window survives into the current)
-- returns 1 if allowed, 0 if denied
local limit = tonumber(ARGV[1])
local cost = tonumber(ARGV[2])
local elapsed = tonumber(ARGV[3])
local ttl = tonumber(ARGV[4])

local current = tonumber(redis.call('GET', KEYS[1]) or '0')
local previous = tonumber(redis.call('GET', KEYS[2]) or '0')
local estimate = previous * (1 - elapsed) + current

if estimate + cost > limit then
  return -1
end
redis.call('INCRBY', KEYS[1], cost)
redis.call('PEXPIRE', KEYS[1], ttl)
local remaining = limit - (estimate + cost)   -- headroom left after admitting this request
if remaining < 0 then remaining = 0 end
return math.floor(remaining)                   -- remaining (>= 0) when allowed, -1 when denied
