package com.example.scheduler.job.controller;

import com.example.scheduler.job.dto.JobExecutionResponse;
import com.example.scheduler.job.dto.JobRequest;
import com.example.scheduler.job.dto.JobResponse;
import com.example.scheduler.job.dto.RescheduleRequest;
import com.example.scheduler.job.repository.JobExecutionRepository;
import com.example.scheduler.job.service.JobLifecycleService;
import com.example.scheduler.job.service.JobQueryService;
import com.example.scheduler.job.service.JobSubmissionService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/jobs")
@Tag(name = "Jobs", description = "Submit, inspect, cancel, and reschedule jobs")
public class JobController {

    private static final Logger log = LoggerFactory.getLogger(JobController.class);

    private final JobSubmissionService submissionService;
    private final JobQueryService queryService;
    private final JobLifecycleService lifecycleService;
    private final JobExecutionRepository jobExecutionRepository;

    public JobController(
            JobSubmissionService submissionService,
            JobQueryService queryService,
            JobLifecycleService lifecycleService,
            JobExecutionRepository jobExecutionRepository
    ) {
        this.submissionService = submissionService;
        this.queryService = queryService;
        this.lifecycleService = lifecycleService;
        this.jobExecutionRepository = jobExecutionRepository;
    }

    @PostMapping
    @Operation(
            summary = "Submit a job",
            description = "Returns 202 for a new job and 200 when the idempotency key already exists.")
    public ResponseEntity<JobResponse> submit(
            @Parameter(description = "Optional idempotency key; replays return the existing job",
                    example = "submit-123")
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Parameter(description = "Client identifier for idempotency scoping", example = "demo")
            @RequestHeader(value = "X-Client-Id", defaultValue = "anonymous") String clientId,
            @Valid @RequestBody JobRequest request
    ) {
        JobSubmissionService.SubmissionResult result =
                submissionService.submit(clientId, idempotencyKey, request);
        HttpStatus status = result.replay() ? HttpStatus.OK : HttpStatus.ACCEPTED;
        log.info("event=api.job.submit jobId={} replay={} status={}",
                result.job().getId(), result.replay(), status.value());
        return ResponseEntity.status(status).body(JobResponse.from(result.job()));
    }

    @GetMapping("/{jobId}")
    @Operation(summary = "Get a job", description = "Returns the current job state from PostgreSQL.")
    public JobResponse get(@PathVariable UUID jobId) {
        return queryService.get(jobId);
    }

    @GetMapping("/{jobId}/executions")
    @Operation(summary = "List job executions", description = "Returns executions newest first.")
    public List<JobExecutionResponse> executions(@PathVariable UUID jobId) {
        queryService.get(jobId);
        return jobExecutionRepository.findByJobIdOrderByStartedAtDesc(jobId)
                .stream()
                .map(JobExecutionResponse::from)
                .toList();
    }

    @DeleteMapping("/{jobId}")
    @Operation(summary = "Cancel a job", description = "Cancels a scheduled, retrying, or running job.")
    public JobResponse cancel(@PathVariable UUID jobId) {
        return lifecycleService.cancel(jobId);
    }

    @PatchMapping("/{jobId}/schedule")
    @Operation(summary = "Reschedule a job", description = "Moves a cancelled or dead job back to SCHEDULED.")
    public JobResponse reschedule(
            @PathVariable UUID jobId,
            @Valid @RequestBody RescheduleRequest request
    ) {
        return lifecycleService.reschedule(jobId, request.scheduledAt(), request.resetAttempts());
    }
}
