package com.example.scheduler.worker.executor;

import com.example.scheduler.common.exception.JobExecutionException;
import com.example.scheduler.worker.support.JobExecutionContext;

public interface JobExecutor {

    String type();

    void execute(JobExecutionContext context) throws JobExecutionException;
}
