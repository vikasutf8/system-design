package com.example.scheduler.recovery;

import com.example.scheduler.common.config.SchedulerProperties;
import com.example.scheduler.dispatch.service.LeaderElectionService;
import com.example.scheduler.job.entity.CronDefinition;
import com.example.scheduler.job.repository.CronDefinitionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;

@Service
public class CronService {

    private static final Logger log = LoggerFactory.getLogger(CronService.class);

    private final CronDefinitionRepository cronDefinitionRepository;
    private final CronFireService cronFireService;
    private final LeaderElectionService leaderElectionService;
    private final SchedulerProperties properties;

    public CronService(
            CronDefinitionRepository cronDefinitionRepository,
            CronFireService cronFireService,
            LeaderElectionService leaderElectionService,
            SchedulerProperties properties
    ) {
        this.cronDefinitionRepository = cronDefinitionRepository;
        this.cronFireService = cronFireService;
        this.leaderElectionService = leaderElectionService;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${scheduler.cron.interval-ms:1000}")
    public void fireDueDefinitions() {
        if (!properties.cron().enabled() || !leaderElectionService.isLeader()) {
            return;
        }

        Instant now = Instant.now();
        List<CronDefinition> due = cronDefinitionRepository
                .findByEnabledTrueAndNextFireAtLessThanEqual(now);

        for (CronDefinition definition : due) {
            try {
                ZonedDateTime current = definition.getNextFireAt()
                        .atZone(ZoneId.of(definition.getTimezone()));
                ZonedDateTime next = CronExpression.parse(definition.getCronExpr()).next(current);
                if (next == null) {
                    log.warn("event=cron.no_next_fire cronId={} name={}",
                            definition.getId(), definition.getName());
                    continue;
                }

                cronFireService.fire(
                        definition,
                        definition.getNextFireAt(),
                        next.toInstant());
            } catch (RuntimeException error) {
                log.error("event=cron.fire.failed cronId={} name={} errorClass={}",
                        definition.getId(), definition.getName(),
                        error.getClass().getSimpleName(), error);
            }
        }
    }
}
