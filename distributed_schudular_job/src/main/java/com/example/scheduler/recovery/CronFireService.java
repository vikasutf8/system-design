package com.example.scheduler.recovery;

import com.example.scheduler.job.entity.CronDefinition;
import com.example.scheduler.job.entity.Job;
import com.example.scheduler.job.service.JobWriteService;
import com.example.scheduler.observability.metrics.SchedulerMetrics;
import com.example.scheduler.outbox.entity.OutboxEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

@Service
public class CronFireService {

    private static final Logger log = LoggerFactory.getLogger(CronFireService.class);

    private final JdbcTemplate jdbcTemplate;
    private final JobWriteService jobWriteService;
    private final SchedulerMetrics metrics;

    public CronFireService(
            JdbcTemplate jdbcTemplate,
            JobWriteService jobWriteService,
            SchedulerMetrics metrics
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.jobWriteService = jobWriteService;
        this.metrics = metrics;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void fire(CronDefinition definition, Instant fireTime, Instant nextFireTime) {
        int advanced = jdbcTemplate.update("""
                UPDATE cron_definitions
                SET next_fire_at = ?, updated_at = ?
                WHERE id = ?
                  AND next_fire_at = ?
                """, Timestamp.from(nextFireTime), Timestamp.from(fireTime),
                definition.getId(), Timestamp.from(fireTime));

        if (advanced != 1) {
            metrics.recordCronDuplicate();
            log.info("event=cron.duplicate_skipped cronId={} name={} fireTime={}",
                    definition.getId(), definition.getName(), fireTime);
            return;
        }

        UUID jobId = UUID.randomUUID();
        Job job = Job.newCronJob(
                jobId,
                "cron:" + definition.getName(),
                definition.getJobType(),
                definition.getPayload(),
                definition.getId(),
                fireTime,
                definition.getMaxAttempts(),
                fireTime
        );
        jobWriteService.create(job, OutboxEntry.pending(jobId, job.getGeneration(), fireTime));
        metrics.recordSubmitted(job.getType());
        log.info("event=cron.job.created cronId={} name={} jobId={} fireTime={} nextFireTime={}",
                definition.getId(), definition.getName(), jobId, fireTime, nextFireTime);
    }
}
