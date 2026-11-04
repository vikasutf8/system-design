package com.example.scheduler.job.repository;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class JobStateDao {

    private static final int MAX_ERROR_LENGTH = 2000;

    private final JdbcTemplate jdbcTemplate;

    public JobStateDao(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public Optional<ClaimedJob> claim(UUID id, long generation, Instant leaseUntil) {
        String sql = """
                UPDATE jobs
                SET status = 'RUNNING',
                    attempts = attempts + 1,
                    locked_until = ?,
                    updated_at = now()
                WHERE id = ?
                  AND generation = ?
                  AND status IN ('SCHEDULED', 'RETRYING')
                  AND attempts < max_attempts
                RETURNING id, type, payload::text AS payload, attempts, max_attempts,
                          generation, scheduled_at
                """;
        try {
            ClaimedJob claimed = jdbcTemplate.queryForObject(sql, (rs, rowNum) -> new ClaimedJob(
                    rs.getObject("id", UUID.class),
                    rs.getString("type"),
                    rs.getString("payload"),
                    rs.getInt("attempts"),
                    rs.getInt("max_attempts"),
                    rs.getLong("generation"),
                    rs.getTimestamp("scheduled_at").toInstant()
            ), Timestamp.from(leaseUntil), id, generation);
            return Optional.ofNullable(claimed);
        } catch (EmptyResultDataAccessException error) {
            return Optional.empty();
        }
    }

    public boolean markSucceeded(UUID id, long generation) {
        int updated = jdbcTemplate.update("""
                UPDATE jobs
                SET status = 'SUCCEEDED',
                    last_error = NULL,
                    locked_until = NULL,
                    updated_at = now()
                WHERE id = ?
                  AND generation = ?
                  AND status = 'RUNNING'
                """, id, generation);
        return updated == 1;
    }

    public Optional<Long> markRetrying(UUID id, long generation, Instant nextAttemptAt, String error) {
        String sql = """
                UPDATE jobs
                SET status = 'RETRYING',
                    generation = generation + 1,
                    scheduled_at = ?,
                    last_error = ?,
                    locked_until = NULL,
                    updated_at = now()
                WHERE id = ?
                  AND generation = ?
                  AND status = 'RUNNING'
                RETURNING generation
                """;
        try {
            Long nextGeneration = jdbcTemplate.queryForObject(
                    sql, Long.class,
                    Timestamp.from(nextAttemptAt),
                    truncate(error),
                    id,
                    generation);
            return Optional.ofNullable(nextGeneration);
        } catch (EmptyResultDataAccessException exception) {
            return Optional.empty();
        }
    }

    public boolean markDead(UUID id, long generation, String error) {
        int updated = jdbcTemplate.update("""
                UPDATE jobs
                SET status = 'DEAD',
                    last_error = ?,
                    locked_until = NULL,
                    updated_at = now()
                WHERE id = ?
                  AND generation = ?
                  AND status = 'RUNNING'
                """, truncate(error), id, generation);
        return updated == 1;
    }

    public boolean cancel(UUID id) {
        int updated = jdbcTemplate.update("""
                UPDATE jobs
                SET status = 'CANCELLED',
                    generation = generation + 1,
                    locked_until = NULL,
                    updated_at = now()
                WHERE id = ?
                  AND status IN ('SCHEDULED', 'RETRYING', 'RUNNING')
                """, id);
        return updated == 1;
    }

    public boolean reschedule(UUID id, Instant scheduledAt, boolean resetAttempts) {
        int updated = jdbcTemplate.update("""
                UPDATE jobs
                SET status = 'SCHEDULED',
                    generation = generation + 1,
                    scheduled_at = ?,
                    attempts = CASE WHEN ? THEN 0 ELSE attempts END,
                    last_error = NULL,
                    locked_until = NULL,
                    updated_at = now()
                WHERE id = ?
                  AND status IN ('SCHEDULED', 'RETRYING', 'DEAD')
                """, Timestamp.from(scheduledAt), resetAttempts, id);
        return updated == 1;
    }

    public List<RunningJob> findExpiredRunning(int limit) {
        String sql = """
                SELECT id, type, payload::text AS payload, attempts, max_attempts,
                       generation, locked_until
                FROM jobs
                WHERE status = 'RUNNING'
                  AND locked_until < now()
                ORDER BY locked_until
                LIMIT ?
                """;
        return jdbcTemplate.query(sql, (rs, rowNum) -> new RunningJob(
                rs.getObject("id", UUID.class),
                rs.getString("type"),
                rs.getString("payload"),
                rs.getInt("attempts"),
                rs.getInt("max_attempts"),
                rs.getLong("generation"),
                rs.getTimestamp("locked_until").toInstant()
        ), limit);
    }

    public List<ScheduledJob> findReconcileCandidates(int limit) {
        String sql = """
                SELECT id, type, payload::text AS payload, attempts, max_attempts,
                       generation, scheduled_at
                FROM jobs
                WHERE status IN ('SCHEDULED', 'RETRYING')
                  AND scheduled_at <= now() + interval '5 minutes'
                ORDER BY scheduled_at
                LIMIT ?
                """;
        return jdbcTemplate.query(sql, (rs, rowNum) -> new ScheduledJob(
                rs.getObject("id", UUID.class),
                rs.getString("type"),
                rs.getString("payload"),
                rs.getInt("attempts"),
                rs.getInt("max_attempts"),
                rs.getLong("generation"),
                rs.getTimestamp("scheduled_at").toInstant()
        ), limit);
    }

    private String truncate(String error) {
        if (error == null) {
            return null;
        }
        return error.length() <= MAX_ERROR_LENGTH ? error : error.substring(0, MAX_ERROR_LENGTH);
    }
}
