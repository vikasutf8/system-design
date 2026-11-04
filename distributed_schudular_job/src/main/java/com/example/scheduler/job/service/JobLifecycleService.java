package com.example.scheduler.job.service;

import com.example.scheduler.common.exception.ConflictException;
import com.example.scheduler.dispatch.service.DispatchService;
import com.example.scheduler.job.dto.JobResponse;
import com.example.scheduler.job.entity.Job;
import com.example.scheduler.job.repository.JobRepository;
import com.example.scheduler.job.repository.JobStateDao;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.UUID;

@Service
public class JobLifecycleService {

    private static final Logger log = LoggerFactory.getLogger(JobLifecycleService.class);

    private final JobRepository jobRepository;
    private final JobStateDao jobStateDao;
    private final DispatchService dispatchService;

    public JobLifecycleService(
            JobRepository jobRepository,
            JobStateDao jobStateDao,
            DispatchService dispatchService
    ) {
        this.jobRepository = jobRepository;
        this.jobStateDao = jobStateDao;
        this.dispatchService = dispatchService;
    }

    public JobResponse cancel(UUID jobId) {
        if (!jobStateDao.cancel(jobId)) {
            ensureExists(jobId);
            throw new ConflictException("Job cannot be cancelled in its current state: " + jobId);
        }
        Job job = jobRepository.findById(jobId)
                .orElseThrow(() -> new ConflictException("Job disappeared after cancel: " + jobId));
        dispatchService.removeScheduled(jobId);
        dispatchService.refreshHash(job);
        log.info("event=job.cancelled jobId={} generation={}", jobId, job.getGeneration());
        return JobResponse.from(job);
    }

    public JobResponse reschedule(UUID jobId, Instant scheduledAt, boolean resetAttempts) {
        if (!jobStateDao.reschedule(jobId, scheduledAt, resetAttempts)) {
            ensureExists(jobId);
            throw new ConflictException("Job cannot be rescheduled in its current state: " + jobId);
        }
        Job job = jobRepository.findById(jobId)
                .orElseThrow(() -> new ConflictException("Job disappeared after reschedule: " + jobId));
        dispatchService.refreshHash(job);
        dispatchService.schedule(jobId, job.getScheduledAt());
        log.info("event=job.rescheduled jobId={} scheduledAt={} resetAttempts={} generation={}",
                jobId, job.getScheduledAt(), resetAttempts, job.getGeneration());
        return JobResponse.from(job);
    }

    private void ensureExists(UUID jobId) {
        if (!jobRepository.existsById(jobId)) {
            throw new com.example.scheduler.common.exception.NotFoundException("Job not found: " + jobId);
        }
    }
}
