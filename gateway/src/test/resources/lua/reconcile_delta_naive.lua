-- THE ALGORITHM THE 18 SEPTEMBER DESIGN PROPOSED, KEPT ONLY AS THE REPRODUCTION OF ITS DEFECT (review P1):
-- SADD the operation id, then INCRBY. Redis scripts are atomic but do not roll back: when INCRBY fails, the marker
-- survives, and a later replay reads "duplicate" for an adjustment that never happened. Never ship this.
-- KEYS[1] = counter, KEYS[2] = applied set; ARGV[1] = op id, ARGV[2] = delta
if redis.call('SADD', KEYS[2], ARGV[1]) == 0 then
  return 'duplicate'
end
redis.call('INCRBY', KEYS[1], ARGV[2])
return 'applied'
