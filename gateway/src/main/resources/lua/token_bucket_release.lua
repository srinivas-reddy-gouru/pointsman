-- Token bucket RELEASE = a capped REFUND, never a DECR (a DECR would corrupt the {tokens, ts} pair).
-- It reads the LIVE tokens field — time may have passed and other requests may have hit the bucket
-- between this request's acquire and release — and caps the sum at capacity, so it never refunds to a
-- stale remembered value or overflows the bucket. ts is left untouched (refill timing is independent of
-- the refund). No-op if the key already expired.
--
-- KEYS[1] = bucket key
-- ARGV[1] = capacity
-- ARGV[2] = cost  (tokens to refund)
-- returns 1 if refunded, 0 if the bucket had expired (nothing to refund)
local capacity = tonumber(ARGV[1])
local cost = tonumber(ARGV[2])

local tokens = redis.call('HGET', KEYS[1], 'tokens')
if tokens == false then
  return 0                                     -- bucket expired → no-op
end

local refunded = math.min(capacity, tonumber(tokens) + cost)
redis.call('HSET', KEYS[1], 'tokens', string.format('%.6f', refunded))   -- ts untouched
return 1
