package com.example.scheduler.recovery;

import com.example.scheduler.common.config.SchedulerProperties;
import com.example.scheduler.dispatch.redis.JobHashStore;
import com.example.scheduler.dispatch.service.DispatchService;
import com.example.scheduler.job.repository.JobStateDao;
import com.example.scheduler.job.repository.ScheduledJob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class Reconciler {

    private static final Logger log = LoggerFactory.getLogger(Reconciler.class);

    private final JobStateDao jobStateDao;
    private final JobHashStore jobHashStore;
    private final DispatchService dispatchService;
    private final SchedulerProperties properties;

    public Reconciler(
            JobStateDao jobStateDao,
            JobHashStore jobHashStore,
            DispatchService dispatchService,
            SchedulerProperties properties
    ) {
        this.jobStateDao = jobStateDao;
        this.jobHashStore = jobHashStore;
        this.dispatchService = dispatchService;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${scheduler.recovery.reconcile-interval-ms:30000}")
    public void reconcile() {
        List<ScheduledJob> candidates = jobStateDao.findReconcileCandidates(
                properties.recovery().batchSize());
        int repaired = 0;

        for (ScheduledJob job : candidates) {
            try {
                String status = job.attempts() > 0 ? "RETRYING" : "SCHEDULED";
                jobHashStore.write(job, status);
                dispatchService.schedule(job.id(), job.scheduledAt());
                repaired++;
            } catch (RuntimeException error) {
                log.warn("event=reconcile.failed jobId={} errorClass={}",
                        job.id(), error.getClass().getSimpleName());
            }
        }

        if (repaired > 0) {
            log.info("event=reconcile.completed repaired={} scanned={}", repaired, candidates.size());
        }
    }
}
