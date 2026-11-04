package com.example.scheduler.worker.executor;

import com.example.scheduler.worker.support.JobExecutionContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class NoopJobExecutor implements JobExecutor {

    private static final Logger log = LoggerFactory.getLogger(NoopJobExecutor.class);

    @Override
    public String type() {
        return "NOOP";
    }

    @Override
    public void execute(JobExecutionContext context) {
        log.info("event=job.noop.executed jobId={} generation={} attempt={}",
                context.jobId(), context.generation(), context.attempt());
    }
}
