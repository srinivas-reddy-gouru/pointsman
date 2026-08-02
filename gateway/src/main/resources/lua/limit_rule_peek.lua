-- The counting shadow's read: the stored token count of one bucket, floored to a whole
-- number, or -1 when the bucket does not exist. Read-only - the one script in this
-- directory that mutates nothing.
local v = redis.call('HGET', KEYS[1], 'tokens')
if v then
  return math.floor(tonumber(v))
else
  return -1
end
