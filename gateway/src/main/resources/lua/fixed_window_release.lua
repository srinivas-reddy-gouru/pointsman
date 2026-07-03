-- Fixed window RELEASE = DECR the window counter (clamped at 0).
--
-- KEYS[1] = the window counter (rl:fw:...:m<bucket>)
-- ARGV[1] = cost
local v = redis.call('DECRBY', KEYS[1], tonumber(ARGV[1]))
if v < 0 then
  redis.call('INCRBY', KEYS[1], -v)   -- composing clamp to 0 (not SET 0 — see window_adjust.lua)
end
return 1
