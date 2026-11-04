package com.example.scheduler.recovery;

import com.example.scheduler.common.exception.NotFoundException;
import com.example.scheduler.dispatch.redis.RedisKeys;
import com.example.scheduler.job.dto.DlqRecord;
import com.example.scheduler.job.dto.JobResponse;
import com.example.scheduler.job.service.JobLifecycleService;
import com.example.scheduler.observability.metrics.SchedulerMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.Limit;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class DlqService {

    private static final Logger log = LoggerFactory.getLogger(DlqService.class);

    private final StringRedisTemplate redisTemplate;
    private final RedisKeys redisKeys;
    private final JobLifecycleService jobLifecycleService;
    private final SchedulerMetrics metrics;

    public DlqService(
            StringRedisTemplate redisTemplate,
            RedisKeys redisKeys,
            JobLifecycleService jobLifecycleService,
            SchedulerMetrics metrics
    ) {
        this.redisTemplate = redisTemplate;
        this.redisKeys = redisKeys;
        this.jobLifecycleService = jobLifecycleService;
        this.metrics = metrics;
    }

    public List<DlqRecord> list(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 500));
        List<MapRecord<String, Object, Object>> records = redisTemplate.opsForStream().reverseRange(
                redisKeys.dlq(), Range.unbounded(), Limit.limit().count(safeLimit));
        return records == null
                ? List.of()
                : records.stream().map(this::toDto).toList();
    }

    public JobResponse replay(String recordId) {
        MapRecord<String, Object, Object> record = records().stream()
                .filter(candidate -> candidate.getId().getValue().equals(recordId))
                .findFirst()
                .orElseThrow(() -> new NotFoundException("DLQ record not found: " + recordId));

        String rawJobId = field(record, "job_id");
        try {
            UUID jobId = UUID.fromString(rawJobId);
            JobResponse response = jobLifecycleService.reschedule(jobId, Instant.now(), true);
            redisTemplate.opsForStream().delete(redisKeys.dlq(), recordId);
            metrics.recordDlqReplay();
            log.info("event=dlq.replayed recordId={} jobId={}", recordId, jobId);
            return response;
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Invalid job id in DLQ record: " + recordId);
        }
    }

    private List<MapRecord<String, Object, Object>> records() {
        List<MapRecord<String, Object, Object>> records = redisTemplate.opsForStream()
                .range(redisKeys.dlq(), Range.unbounded());
        return records == null ? List.of() : records;
    }

    private DlqRecord toDto(MapRecord<String, Object, Object> record) {
        return new DlqRecord(
                field(record, "job_id"),
                field(record, "generation"),
                field(record, "type"),
                field(record, "error_class"),
                field(record, "error"),
                field(record, "failed_at")
        );
    }

    private String field(MapRecord<String, Object, Object> record, String name) {
        Object value = record.getValue().get(name);
        return value == null ? null : value.toString();
    }
}
