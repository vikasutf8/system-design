-- KEYS[1] = ready:{s}
-- KEYS[2] = dlq:{s}
-- ARGV[1] = jobId
-- ARGV[2] = generation
-- ARGV[3] = type
-- ARGV[4] = errorClass
-- ARGV[5] = error
-- ARGV[6] = failedAtMs
-- ARGV[7] = ready message id
-- returns 1

redis.call('XADD', KEYS[2], '*',
    'job_id', ARGV[1],
    'generation', ARGV[2],
    'type', ARGV[3],
    'error_class', ARGV[4],
    'error', ARGV[5],
    'failed_at', ARGV[6])

redis.call('XACK', KEYS[1], 'workers', ARGV[7])
return 1
