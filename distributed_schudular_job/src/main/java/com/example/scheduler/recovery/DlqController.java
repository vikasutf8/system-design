package com.example.scheduler.recovery;

import com.example.scheduler.job.dto.DlqRecord;
import com.example.scheduler.job.dto.JobResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/dlq")
@Tag(name = "Dead Letter Queue", description = "Inspect and replay exhausted jobs")
public class DlqController {

    private final DlqService dlqService;

    public DlqController(DlqService dlqService) {
        this.dlqService = dlqService;
    }

    @GetMapping
    @Operation(summary = "List dead-letter records", description = "Returns newest records first, up to 500.")
    public List<DlqRecord> list(@RequestParam(defaultValue = "50") int limit) {
        return dlqService.list(limit);
    }

    @PostMapping("/{recordId}/replay")
    @Operation(summary = "Replay a dead-letter record", description = "Reschedules the job and removes the DLQ record.")
    public JobResponse replay(@PathVariable String recordId) {
        return dlqService.replay(recordId);
    }
}
