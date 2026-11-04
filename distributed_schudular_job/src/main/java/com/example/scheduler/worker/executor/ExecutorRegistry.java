package com.example.scheduler.worker.executor;

import com.example.scheduler.job.service.JobTypeCatalog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Component
public class ExecutorRegistry implements JobTypeCatalog {

    private static final Logger log = LoggerFactory.getLogger(ExecutorRegistry.class);

    private final Map<String, JobExecutor> executors;

    public ExecutorRegistry(List<JobExecutor> discoveredExecutors) {
        Map<String, JobExecutor> map = new LinkedHashMap<>();
        for (JobExecutor executor : discoveredExecutors) {
            JobExecutor previous = map.putIfAbsent(executor.type(), executor);
            if (previous != null) {
                throw new IllegalStateException("Duplicate job executor for type " + executor.type());
            }
        }
        this.executors = Map.copyOf(map);
        log.info("event=executor.registry.initialized types={}", this.executors.keySet());
    }

    @Override
    public boolean supports(String type) {
        return executors.containsKey(type);
    }

    public Optional<JobExecutor> find(String type) {
        return Optional.ofNullable(executors.get(type));
    }

    public Set<String> types() {
        return executors.keySet();
    }
}
