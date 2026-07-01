-- Concurrency RELEASE = remove this request's member from the ZSET (the in-flight slot is freed exactly,
-- by id, so releasing one request never disturbs other live requests).
--
-- KEYS[1] = conc:<scope>
-- ARGV[1] = request_id
redis.call('ZREM', KEYS[1], ARGV[1])
return 1
