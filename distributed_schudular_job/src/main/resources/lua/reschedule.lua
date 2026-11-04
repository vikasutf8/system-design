-- KEYS[1] = scheduled:{s}
-- KEYS[2] = ready:{s}
-- ARGV[1] = jobId
-- ARGV[2] = nextScoreMs
-- ARGV[3] = attempts
-- ARGV[4] = generation
-- ARGV[5] = ready message id
-- ARGV[6] = shard
-- returns 1

local jobKey = 'job:{' .. ARGV[6] .. '}:' .. ARGV[1]
redis.call('HSET', jobKey,
    'status', 'RETRYING',
    'attempts', ARGV[3],
    'generation', ARGV[4],
    'scheduled_at', ARGV[2],
    'updated_at', ARGV[2])

redis.call('ZADD', KEYS[1], ARGV[2], ARGV[1])
redis.call('XACK', KEYS[2], 'workers', ARGV[5])
return 1
