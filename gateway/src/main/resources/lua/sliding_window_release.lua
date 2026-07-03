-- Sliding window RELEASE = DECR the current-window counter (clamped at 0 so a stray release can't drive
-- it negative and grant phantom headroom).
--
-- KEYS[1] = current window counter
-- ARGV[1] = cost
local v = redis.call('DECRBY', KEYS[1], tonumber(ARGV[1]))
if v < 0 then
  redis.call('INCRBY', KEYS[1], -v)   -- composing clamp to 0 (not SET 0 — see window_adjust.lua)
end
return 1
