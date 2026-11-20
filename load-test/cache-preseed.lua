-- cache-preseed.lua (run-cache-cap-probe.sh). Clones ONE gateway-written L2 entry - its index hash and its response body -
-- under new ids in the SAME namespace, byte for byte (DUMP/RESTORE), with the given TTL. A fixture tool for a dedicated
-- disposable cache Redis; never for a shared one.
-- ARGV[1] index hash key (pointsmancache:<ns>:<id>)  ARGV[2] body key (pointsmanresp:<id>)
-- ARGV[3] first clone number  ARGV[4] clone count  ARGV[5] TTL in milliseconds
-- Clone n is <hash key>p<n> and <body key>p<n>: the id the index derives from the key equals the body key's id.
-- Returns the number of pairs restored, or -1 when either source is missing (nothing restored).
local doc = redis.call('DUMP', ARGV[1])
local body = redis.call('DUMP', ARGV[2])
if not doc or not body then
  return -1
end
local first, count, ttl = tonumber(ARGV[3]), tonumber(ARGV[4]), tonumber(ARGV[5])
for i = first, first + count - 1 do
  redis.call('RESTORE', ARGV[1] .. 'p' .. i, ttl, doc)
  redis.call('RESTORE', ARGV[2] .. 'p' .. i, ttl, body)
end
return count
