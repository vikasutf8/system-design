package com.example.scheduler.outbox.service;

import com.example.scheduler.common.config.SchedulerProperties;
import com.example.scheduler.dispatch.redis.JobHashStore;
import com.example.scheduler.dispatch.service.DispatchService;
import com.example.scheduler.job.entity.Job;
import com.example.scheduler.job.entity.JobStatus;
import com.example.scheduler.job.repository.JobRepository;
import com.example.scheduler.observability.metrics.SchedulerMetrics;
import com.example.scheduler.outbox.repository.OutboxDao;
import com.example.scheduler.outbox.repository.OutboxRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@Service
public class OutboxRelayService {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelayService.class);

    private final OutboxDao outboxDao;
    private final JobRepository jobRepository;
    private final JobHashStore jobHashStore;
    private final DispatchService dispatchService;
    private final SchedulerProperties properties;
    private final SchedulerMetrics metrics;

    public OutboxRelayService(
            OutboxDao outboxDao,
            JobRepository jobRepository,
            JobHashStore jobHashStore,
            DispatchService dispatchService,
            SchedulerProperties properties,
            SchedulerMetrics metrics
    ) {
        this.outboxDao = outboxDao;
        this.jobRepository = jobRepository;
        this.jobHashStore = jobHashStore;
        this.dispatchService = dispatchService;
        this.properties = properties;
        this.metrics = metrics;
    }

    @Scheduled(fixedDelayString = "${scheduler.outbox.relay-interval-ms:500}")
    @Transactional
    public void relay() {
        try {
            List<OutboxRow> rows = outboxDao.findPendingForUpdate(properties.outbox().batchSize());
            if (rows.isEmpty()) {
                return;
            }

            List<Long> sent = new ArrayList<>(rows.size());
            for (OutboxRow row : rows) {
                Job job = jobRepository.findById(row.jobId()).orElse(null);
                if (job == null) {
                    log.error("event=outbox.job_missing outboxId={} jobId={}", row.id(), row.jobId());
                    sent.add(row.id());
                    continue;
                }
                if (job.getStatus() == JobStatus.CANCELLED
                        || job.getStatus() == JobStatus.SUCCEEDED
                        || job.getStatus() == JobStatus.DEAD) {
                    log.info("event=outbox.skipped_terminal jobId={} status={}",
                            job.getId(), job.getStatus());
                    sent.add(row.id());
                    continue;
                }

                jobHashStore.write(job);
                dispatchService.schedule(job.getId(), job.getScheduledAt());
                sent.add(row.id());
                log.debug("event=outbox.relayed outboxId={} jobId={} scheduledAt={}",
                        row.id(), job.getId(), job.getScheduledAt());
            }

            outboxDao.markSent(sent, Instant.now());
            log.info("event=outbox.batch.completed processed={}", sent.size());
        } catch (RuntimeException error) {
            metrics.recordOutboxFailure(error.getClass().getSimpleName());
            log.error("event=outbox.batch.failed errorClass={}", error.getClass().getSimpleName(), error);
            throw error;
        }
    }
}
