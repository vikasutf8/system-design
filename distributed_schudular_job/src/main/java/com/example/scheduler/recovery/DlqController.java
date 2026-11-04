package com.example.scheduler.recovery;

import com.example.scheduler.job.dto.DlqRecord;
import com.example.scheduler.job.dto.JobResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/dlq")
public class DlqController {

    private final DlqService dlqService;

    public DlqController(DlqService dlqService) {
        this.dlqService = dlqService;
    }

    @GetMapping
    public List<DlqRecord> list(@RequestParam(defaultValue = "50") int limit) {
        return dlqService.list(limit);
    }

    @PostMapping("/{recordId}/replay")
    public JobResponse replay(@PathVariable String recordId) {
        return dlqService.replay(recordId);
    }
}
