package com.example.scheduler.job.service;

import com.example.scheduler.job.entity.Job;
import com.example.scheduler.job.repository.JobRepository;
import com.example.scheduler.outbox.entity.OutboxEntry;
import com.example.scheduler.outbox.repository.OutboxRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class JobWriteService {

    private static final Logger log = LoggerFactory.getLogger(JobWriteService.class);

    private final JobRepository jobRepository;
    private final OutboxRepository outboxRepository;

    public JobWriteService(JobRepository jobRepository, OutboxRepository outboxRepository) {
        this.jobRepository = jobRepository;
        this.outboxRepository = outboxRepository;
    }

    @Transactional
    public Job create(Job job, OutboxEntry outboxEntry) {
        jobRepository.save(job);
        outboxRepository.save(outboxEntry);
        log.info("event=job.persisted jobId={} type={} generation={} scheduledAt={}",
                job.getId(), job.getType(), job.getGeneration(), job.getScheduledAt());
        return job;
    }
}
