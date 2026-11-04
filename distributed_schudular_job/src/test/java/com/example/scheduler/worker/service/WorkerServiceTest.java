package com.example.scheduler.worker.service;

import com.example.scheduler.common.config.SchedulerProperties;
import com.example.scheduler.common.exception.JobExecutionException;
import com.example.scheduler.dispatch.service.DispatchService;
import com.example.scheduler.job.entity.JobExecution;
import com.example.scheduler.job.repository.ClaimedJob;
import com.example.scheduler.job.repository.JobExecutionRepository;
import com.example.scheduler.job.repository.JobStateDao;
import com.example.scheduler.observability.metrics.SchedulerMetrics;
import com.example.scheduler.worker.executor.ExecutorRegistry;
import com.example.scheduler.worker.executor.JobExecutor;
import com.example.scheduler.worker.support.JobExecutionContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkerServiceTest {

    private final UUID jobId = UUID.randomUUID();
    private final RecordId recordId = RecordId.of("1700000000000-0");

    private JobStateDao jobStateDao;
    private JobExecutionRepository executionRepository;
    private ExecutorRegistry executorRegistry;
    private RetryPolicy retryPolicy;
    private DispatchService dispatchService;
    private SchedulerMetrics metrics;
    private WorkerService workerService;

    @BeforeEach
    void setUp() {
        jobStateDao = mock(JobStateDao.class);
        executionRepository = mock(JobExecutionRepository.class);
        executorRegistry = mock(ExecutorRegistry.class);
        retryPolicy = mock(RetryPolicy.class);
        dispatchService = mock(DispatchService.class);
        metrics = mock(SchedulerMetrics.class);

        workerService = new WorkerService(
                jobStateDao,
                executionRepository,
                executorRegistry,
                retryPolicy,
                dispatchService,
                metrics,
                properties(),
                new ObjectMapper()
        );

        when(executionRepository.save(any(JobExecution.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
    }

    @Test
    void marksJobSucceededAndAcknowledgesMessage() {
        ClaimedJob job = claimedJob(1, 3);
        when(jobStateDao.claim(eq(jobId), eq(1L), any())).thenReturn(Optional.of(job));
        when(executorRegistry.find("NOOP")).thenReturn(Optional.of(successfulExecutor()));
        when(jobStateDao.markSucceeded(jobId, 1L)).thenReturn(true);

        workerService.process(record());

        verify(jobStateDao).markSucceeded(jobId, 1L);
        verify(dispatchService).updateHash(job, "RUNNING");
        verify(dispatchService).updateHash(job, "SUCCEEDED");
        verify(dispatchService).ack(recordId);
        verify(metrics).recordExecution(eq("NOOP"), eq("SUCCEEDED"), anyLong());

        ArgumentCaptor<JobExecution> executions = ArgumentCaptor.forClass(JobExecution.class);
        verify(executionRepository, org.mockito.Mockito.times(2)).save(executions.capture());
        assertThat(executions.getAllValues().getLast().getResult()).isEqualTo("SUCCEEDED");
    }

    @Test
    void reschedulesRetryableFailureAndAcknowledgesMessage() {
        ClaimedJob job = claimedJob(1, 3);
        when(jobStateDao.claim(eq(jobId), eq(1L), any())).thenReturn(Optional.of(job));
        when(executorRegistry.find("NOOP")).thenReturn(Optional.of(failingExecutor(true)));
        when(jobStateDao.markRetrying(eq(jobId), eq(1L), any(), eq("temporary")))
                .thenReturn(Optional.of(2L));
        when(retryPolicy.nextAttemptAt(eq(1), any())).thenReturn(Instant.now().plusSeconds(5));

        workerService.process(record());

        verify(jobStateDao).markRetrying(eq(jobId), eq(1L), any(), eq("temporary"));
        verify(dispatchService).updateHash(job, "RUNNING");
        verify(dispatchService, never()).updateHash(job, "SUCCEEDED");
        verify(dispatchService, never()).updateHash(job, "DEAD");
        verify(dispatchService).rescheduleAndAck(eq(jobId), any(), eq(1), eq(2L), eq(recordId));
        verify(dispatchService, never()).deadLetterAndAck(any(), anyLong(), any(), any(), any(), any());
    }

    @Test
    void deadLettersPermanentFailureAndAcknowledgesMessage() {
        ClaimedJob job = claimedJob(1, 3);
        when(jobStateDao.claim(eq(jobId), eq(1L), any())).thenReturn(Optional.of(job));
        when(executorRegistry.find("NOOP")).thenReturn(Optional.of(failingExecutor(false)));
        when(jobStateDao.markDead(jobId, 1L, "permanent")).thenReturn(true);

        workerService.process(record());

        verify(jobStateDao).markDead(jobId, 1L, "permanent");
        verify(dispatchService).updateHash(job, "RUNNING");
        verify(dispatchService).updateHash(job, "DEAD");
        verify(dispatchService).deadLetterAndAck(
                eq(jobId), eq(1L), eq("NOOP"), eq("Permanent"), eq("permanent"), eq(recordId));
    }

    @Test
    void acknowledgesStaleMessageWithoutExecuting() {
        when(jobStateDao.claim(eq(jobId), eq(1L), any())).thenReturn(Optional.empty());

        workerService.process(record());

        verify(dispatchService).ack(recordId);
        verify(executorRegistry, never()).find(any());
        verify(metrics).recordStale("claim");
    }

    private MapRecord<String, Object, Object> record() {
        return MapRecord.<String, Object, Object>create("ready:{0}", Map.of(
                "job_id", jobId.toString(),
                "generation", "1",
                "type", "NOOP"
        )).withId(recordId);
    }

    private ClaimedJob claimedJob(int attempts, int maxAttempts) {
        return new ClaimedJob(jobId, "NOOP", "{}", attempts, maxAttempts, 1L, Instant.now());
    }

    private JobExecutor successfulExecutor() {
        return new JobExecutor() {
            @Override
            public String type() {
                return "NOOP";
            }

            @Override
            public void execute(JobExecutionContext context) {
            }
        };
    }

    private JobExecutor failingExecutor(boolean retryable) {
        return new JobExecutor() {
            @Override
            public String type() {
                return "NOOP";
            }

            @Override
            public void execute(JobExecutionContext context) throws JobExecutionException {
                throw new JobExecutionException(
                        retryable ? "temporary" : "permanent",
                        retryable,
                        retryable ? "Temporary" : "Permanent");
            }
        };
    }

    private SchedulerProperties properties() {
        return new SchedulerProperties(
                0,
                new SchedulerProperties.Worker(true, 2, 10, 100, 1_000, 1_000, 1_000, 1_000),
                new SchedulerProperties.Promotion(true, 1_000, 10),
                new SchedulerProperties.Leader(10_000, 3_000),
                new SchedulerProperties.Outbox(500, 10),
                new SchedulerProperties.Retry(1_000, 60_000, 0.2),
                new SchedulerProperties.Recovery(5_000, 30_000, 10),
                new SchedulerProperties.Cron(true, 1_000),
                new SchedulerProperties.Security("", false),
                new SchedulerProperties.Ai(false, "http://localhost", "", "test", 1_000)
        );
    }
}
