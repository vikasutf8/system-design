package com.example.scheduler.outbox.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

@Repository
public class OutboxDao {

    private final JdbcTemplate jdbcTemplate;

    public OutboxDao(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public List<OutboxRow> findPendingForUpdate(int limit) {
        String sql = """
                SELECT id, job_id, generation
                FROM outbox
                WHERE status = 'PENDING'
                ORDER BY id
                LIMIT ?
                FOR UPDATE SKIP LOCKED
                """;
        return jdbcTemplate.query(sql, (rs, rowNum) -> new OutboxRow(
                rs.getLong("id"),
                rs.getObject("job_id", java.util.UUID.class),
                rs.getLong("generation")
        ), limit);
    }

    public void markSent(List<Long> ids, Instant now) {
        if (ids.isEmpty()) {
            return;
        }
        jdbcTemplate.batchUpdate(
                "UPDATE outbox SET status = 'SENT', updated_at = ? WHERE id = ?",
                ids,
                100,
                (statement, id) -> {
                    statement.setTimestamp(1, Timestamp.from(now));
                    statement.setLong(2, id);
                });
    }

    public long countPending() {
        Long count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM outbox WHERE status = 'PENDING'", Long.class);
        return count == null ? 0L : count;
    }
}
