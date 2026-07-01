-- Reconcile a window-counter acquire (an estimate) to the real cost. delta = actual - estimate, applied
-- as an INCRBY (which may be negative). Clamped at 0 so an over-refund can't drive the counter negative
-- and grant phantom headroom. Shared by the fixed- and sliding-window strategies; KEYS[1] is the
-- acquire-time counter key so the reconcile lands on the same window the acquire did.
--
-- KEYS[1] = the acquire-time window counter
-- ARGV[1] = delta  (actual - estimate)
local delta = tonumber(ARGV[1])
local v = redis.call('INCRBY', KEYS[1], delta)
if v < 0 then
  -- Clamp with a COMPOSING INCRBY, not SET 0: adding -v cancels exactly the overshoot while composing with
  -- any other increment reflected in the counter. SET 0 would instead overwrite the field to a fixed value,
  -- discarding increments — correct only because a single EVAL is atomic today, but wrong the moment these
  -- ops stop being one atomic script (the periodic-sync CounterStore seam). INCRBY -v is right in both.
  redis.call('INCRBY', KEYS[1], -v)
end
return 1
