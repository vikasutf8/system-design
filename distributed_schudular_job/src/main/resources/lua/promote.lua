-- KEYS[1] = scheduled:{s}
-- KEYS[2] = ready:{s}
-- KEYS[3] = scheduler:leader:{s}
-- ARGV[1] = nowMs
-- ARGV[2] = batchSize
-- ARGV[3] = leader token
-- ARGV[4] = shard
-- returns { promotedCount, maxLagMs } or { -1, 0 } when the caller is no longer leader

if redis.call('GET', KEYS[3]) ~= ARGV[3] then
    return { -1, 0 }
end

local items = redis.call(
    'ZRANGEBYSCORE', KEYS[1], '-inf', ARGV[1],
    'WITHSCORES', 'LIMIT', 0, ARGV[2]
)

local promoted = 0
local maxLag = 0
local jobPrefix = 'job:{' .. ARGV[4] .. '}:'

for i = 1, #items, 2 do
    local id = items[i]
    local score = tonumber(items[i + 1])
    local lag = tonumber(ARGV[1]) - score
    if lag > maxLag then
        maxLag = lag
    end

    local generation = redis.call('HGET', jobPrefix .. id, 'generation') or '1'
    local jobType = redis.call('HGET', jobPrefix .. id, 'type') or 'UNKNOWN'

    redis.call('XADD', KEYS[2], '*',
        'job_id', id,
        'generation', generation,
        'type', jobType,
        'enqueued_at', ARGV[1])

    redis.call('ZREM', KEYS[1], id)
    promoted = promoted + 1
end

return { promoted, maxLag }
