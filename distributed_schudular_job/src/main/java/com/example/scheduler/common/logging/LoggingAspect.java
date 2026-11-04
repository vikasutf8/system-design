package com.example.scheduler.common.logging;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

@Aspect
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class LoggingAspect {

    private static final Logger log = LoggerFactory.getLogger(LoggingAspect.class);

    @Around("within(@org.springframework.stereotype.Service *) || " +
            "within(@org.springframework.web.bind.annotation.RestController *)")
    public Object logExecution(ProceedingJoinPoint joinPoint) throws Throwable {
        String method = joinPoint.getSignature().toShortString();
        long startedAt = System.nanoTime();
        log.debug("event=method.enter method={}", method);
        try {
            Object result = joinPoint.proceed();
            long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;
            log.debug("event=method.exit method={} durationMs={} outcome=SUCCESS", method, elapsedMs);
            return result;
        } catch (Throwable error) {
            long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;
            log.error("event=method.exit method={} durationMs={} outcome=FAILURE errorClass={}",
                    method, elapsedMs, error.getClass().getSimpleName(), error);
            throw error;
        }
    }
}
