package com.example.scheduler.common.logging;

import org.slf4j.MDC;

import java.util.UUID;

public final class JobLogContext {

    private static final String JOB_ID = "jobId";
    private static final String JOB_TYPE = "jobType";
    private static final String GENERATION = "generation";
    private static final String ATTEMPT = "attempt";
    private static final String WORKER_ID = "workerId";

    private JobLogContext() {
    }

    public static void setJob(UUID jobId, String jobType, long generation, int attempt, String workerId) {
        MDC.put(JOB_ID, jobId.toString());
        MDC.put(JOB_TYPE, jobType == null ? "UNKNOWN" : jobType);
        MDC.put(GENERATION, Long.toString(generation));
        MDC.put(ATTEMPT, Integer.toString(attempt));
        MDC.put(WORKER_ID, workerId);
    }

    public static void clear() {
        MDC.remove(JOB_ID);
        MDC.remove(JOB_TYPE);
        MDC.remove(GENERATION);
        MDC.remove(ATTEMPT);
        MDC.remove(WORKER_ID);
    }
}
