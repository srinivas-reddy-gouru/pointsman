-- Concurrency gauge as a SORTED SET (not INCR/DECR+TTL). member = requestId, score = startMs.
-- Admit: first evict entries older than max_duration_ms (these are crashed-instance leaks — a request
-- that started but whose release never ran), then admit iff fewer than `limit` remain.
--
-- Why a ZSET and not INCR/DECR+TTL: a long stream can run for minutes; with INCR/DECR+TTL a low-traffic
-- scope's key would expire mid-stream, reset to 0, and under-count. Here PEXPIRE is a BACKSTOP only
-- (cleans up a fully-idle scope) — it never keeps a live entry alive, and it never resets the set while
-- entries exist, because each admit refreshes it. Live entries leave only on release or when they age
-- past max_duration_ms, which MUST exceed the longest possible request (see ConcurrencyGauge).
--
-- KEYS[1] = conc:<scope>
-- ARGV[1] = now_ms
-- ARGV[2] = max_duration_ms
-- ARGV[3] = limit
-- ARGV[4] = request_id
-- returns 1 if admitted, 0 if at limit
local now = tonumber(ARGV[1])
local max_dur = tonumber(ARGV[2])
local limit = tonumber(ARGV[3])
local req = ARGV[4]

redis.call('ZREMRANGEBYSCORE', KEYS[1], 0, now - max_dur)   -- reclaim leaks; newer (live) entries untouched
local n = redis.call('ZCARD', KEYS[1])
if n < limit then
  redis.call('ZADD', KEYS[1], now, req)
  redis.call('PEXPIRE', KEYS[1], max_dur * 2)   -- idle-scope cleanup backstop only
  return 1
end
return 0
