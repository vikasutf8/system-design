package com.example.scheduler.outbox.repository;

import com.example.scheduler.outbox.entity.OutboxEntry;
import org.springframework.data.jpa.repository.JpaRepository;

public interface OutboxRepository extends JpaRepository<OutboxEntry, Long> {
}
