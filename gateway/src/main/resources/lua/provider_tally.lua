-- ONE OUTBOUND CALL, ONE ROUND TRIP: both metrics for one subject, incremented and pruned
-- together. The subject is a provider name or a pool member id; the caller invokes this script
-- once per subject, so a request against a pooled provider runs it twice - two subjects, two
-- facts, deliberately (see ProviderHealthRegistry).
--
-- KEYS[1] = the tokens hash    {ptally:<subject>}:tok
-- KEYS[2] = the requests hash  {ptally:<subject>}:req
-- Both carry the SAME hash tag, so Redis Cluster puts them in one slot and this script is legal
-- there. The tag is the subject rather than a tenant: an outbound tally is a fact about a vendor
-- account, not about whose traffic it was, and every tenant's traffic to one provider has to land
-- on one counter or the total is not a total.
--
-- ARGV[1] = second   (the bucket, epoch seconds)
-- ARGV[2] = tokens   (prompt + completion for this call)
-- ARGV[3] = ttl_ms   (whole-hash expiry, so an idle subject disappears rather than lingering)
-- ARGV[4] = cutoff   (buckets at or below this second are outside the window and are deleted)
--
-- WHY A HASH OF SECOND-BUCKETS rather than a plain INCR with a TTL. The window has to be able to
-- SLIDE: a single INCR key with a 60s TTL answers "how much since this key was created", which
-- jumps to zero at the reset instead of ageing out, and a limit read just after the reset sees
-- infinite headroom. Bucketing by second and summing the last 60 keeps the same floor-aligned
-- shape the in-memory version had, so the headroom figure did not change meaning when it moved
-- to Redis - it only became shared.
--
-- The prune is here rather than on read because a read must stay cheap: this is on the request
-- path through QuotaFilter. Pruning on write bounds each hash at roughly the window's worth of
-- fields, which the in-memory version never did - its inner maps grew one entry per second per
-- provider, forever.
redis.call('HINCRBY', KEYS[1], ARGV[1], ARGV[2])
redis.call('HINCRBY', KEYS[2], ARGV[1], 1)
redis.call('PEXPIRE', KEYS[1], ARGV[3])
redis.call('PEXPIRE', KEYS[2], ARGV[3])

local cutoff = tonumber(ARGV[4])
for i = 1, 2 do
  local stale = {}
  for _, field in ipairs(redis.call('HKEYS', KEYS[i])) do
    if tonumber(field) ~= nil and tonumber(field) <= cutoff then
      stale[#stale + 1] = field
    end
  end
  if #stale > 0 then
    redis.call('HDEL', KEYS[i], unpack(stale))
  end
end
return 1
