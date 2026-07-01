-- Reconcile a token-bucket acquire (an estimate) to the real cost. delta = actual - estimate:
--   delta > 0 → consume the extra (tokens MAY go negative — the bucket is legitimately in debt and
--               refills over time; a request that cost more than estimated still owes those tokens);
--   delta < 0 → refund the difference, capped at capacity.
-- ts is left untouched (refill timing is independent of the reconcile). No-op if the bucket expired.
--
-- KEYS[1] = bucket key (the acquire-time key)
-- ARGV[1] = capacity
-- ARGV[2] = delta  (actual - estimate)
-- returns 1 if adjusted, 0 if the bucket had expired
local capacity = tonumber(ARGV[1])
local delta = tonumber(ARGV[2])

local tokens = redis.call('HGET', KEYS[1], 'tokens')
if tokens == false then
  return 0                                     -- expired → no-op
end

tokens = tonumber(tokens) - delta              -- consume (delta>0) or refund (delta<0)
if tokens > capacity then
  tokens = capacity                            -- cap refunds; over-consume may go negative (debt)
end
redis.call('HSET', KEYS[1], 'tokens', string.format('%.6f', tokens))   -- ts untouched
return 1
