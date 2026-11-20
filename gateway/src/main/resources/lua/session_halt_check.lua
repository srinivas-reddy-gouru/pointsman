-- Is this (credential, session) halted? Returns the REMAINING halt in ms - the refusal's honest
-- retry hint - or a non-positive value when no halt stands (-2 no key, -1 no expiry; a marker is
-- always written with a TTL, so -1 does not occur in practice).
return redis.call('PTTL', KEYS[1])
