package com.example.scheduler.job.repository;

import com.example.scheduler.job.entity.CronDefinition;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface CronDefinitionRepository extends JpaRepository<CronDefinition, UUID> {

    List<CronDefinition> findByEnabledTrueAndNextFireAtLessThanEqual(Instant now);
}
