-- The rule cost counter: micros spent within ONE calendar bucket, the bucket id baked into the
-- key name. INCRBY the delta (reserve = +estimate; reconcile = actual - estimate, may be
-- negative) and (re)set the expiry every touch - the TTL is recomputed by the caller as
-- period-remaining plus grace, so refreshing keeps it honest and old buckets die on their own
-- rather than accumulating forever. Clamped at 0 the same composing way window_adjust.lua is:
-- INCRBY -v cancels exactly the overshoot while composing with concurrent increments.
--
-- KEYS[1] = limitrule:<ruleId>:<bucketId>
-- ARGV[1] = delta micros
-- ARGV[2] = ttl_ms  (time left in the period + grace)
local v = redis.call('INCRBY', KEYS[1], ARGV[1])
if v < 0 then
  redis.call('INCRBY', KEYS[1], -v)
end
redis.call('PEXPIRE', KEYS[1], ARGV[2])
return v
