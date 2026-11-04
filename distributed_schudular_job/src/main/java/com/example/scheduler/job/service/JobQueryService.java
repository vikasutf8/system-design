package com.example.scheduler.job.service;

import com.example.scheduler.common.exception.NotFoundException;
import com.example.scheduler.job.dto.JobResponse;
import com.example.scheduler.job.entity.Job;
import com.example.scheduler.job.repository.JobRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class JobQueryService {

    private static final Logger log = LoggerFactory.getLogger(JobQueryService.class);

    private final JobRepository jobRepository;

    public JobQueryService(JobRepository jobRepository) {
        this.jobRepository = jobRepository;
    }

    @Transactional(readOnly = true)
    public JobResponse get(UUID jobId) {
        Job job = getJob(jobId);
        log.debug("event=job.query jobId={} status={} attempts={} generation={}",
                job.getId(), job.getStatus(), job.getAttempts(), job.getGeneration());
        return JobResponse.from(job);
    }

    @Transactional(readOnly = true)
    public Job getJob(UUID jobId) {
        return jobRepository.findById(jobId)
                .orElseThrow(() -> new NotFoundException("Job not found: " + jobId));
    }
}
