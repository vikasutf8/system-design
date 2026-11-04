package com.example.scheduler.job.repository;

import com.example.scheduler.job.entity.JobExecution;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface JobExecutionRepository extends JpaRepository<JobExecution, Long> {

    List<JobExecution> findByJobIdOrderByStartedAtDesc(UUID jobId);
}
