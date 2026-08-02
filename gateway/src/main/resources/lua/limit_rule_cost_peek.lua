-- The counting shadow's cost read: the plain-string counter value (rule cost buckets and
-- fixed-window column buckets both store used micros as a string), or -1 when the key does not
-- exist. Read-only, like limit_rule_peek.lua.
local v = redis.call('GET', KEYS[1])
if v then
  return math.floor(tonumber(v))
else
  return -1
end
