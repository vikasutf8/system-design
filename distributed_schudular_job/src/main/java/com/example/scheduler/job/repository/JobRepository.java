package com.example.scheduler.job.repository;

import com.example.scheduler.job.entity.Job;
import com.example.scheduler.job.entity.JobStatus;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface JobRepository extends JpaRepository<Job, UUID> {

    Optional<Job> findByClientIdAndIdempotencyKey(String clientId, String idempotencyKey);

    long countByStatus(JobStatus status);
}
