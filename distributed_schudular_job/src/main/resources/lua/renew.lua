-- KEYS[1] = scheduler:leader:{s}
-- ARGV[1] = expected token
-- ARGV[2] = ttl milliseconds
-- returns 1 when renewed, 0 when the caller no longer owns the lease

if redis.call('GET', KEYS[1]) == ARGV[1] then
    return redis.call('PEXPIRE', KEYS[1], ARGV[2])
end
return 0
