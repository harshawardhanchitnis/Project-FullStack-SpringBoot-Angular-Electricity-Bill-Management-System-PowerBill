package com.powerbill.analytics.internal;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Periodic ML anomaly scanning and bill-shock alerts, each run by one Core API instance at a time. */
@Component
class AiJobs {
    private static final Logger LOG = LoggerFactory.getLogger(AiJobs.class);
    private final AiService ai;

    AiJobs(AiService ai) {
        this.ai = ai;
    }

    @Scheduled(cron = "${gridiq.ml.scan-cron:0 0 */6 * * *}", zone = "Asia/Kolkata")
    @SchedulerLock(name = "ml-anomaly-scan", lockAtMostFor = "PT1H", lockAtLeastFor = "PT5M")
    void scan() {
        try {
            int found = ai.scanAnomalies("gridiq-anomaly-scan");
            LOG.info("Anomaly scan recorded {} new anomalies", found);
        } catch (RuntimeException error) {
            LOG.warn("Anomaly scan failed ({})", error.getClass().getSimpleName());
        }
    }

    @Scheduled(cron = "${gridiq.ml.budget-cron:0 30 7 * * *}", zone = "Asia/Kolkata")
    @SchedulerLock(name = "ml-budget-watch", lockAtMostFor = "PT30M", lockAtLeastFor = "PT5M")
    void alerts() {
        try {
            int alerts = ai.budgetAlerts("gridiq-budget-watch");
            LOG.info("Budget watch published {} alerts", alerts);
        } catch (RuntimeException error) {
            LOG.warn("Budget watch failed ({})", error.getClass().getSimpleName());
        }
    }
}

/**
 * Runs both AI jobs once after startup, through the {@link AiJobs} proxy so they take the same scheduler locks: when
 * several instances start together, only one of them scans.
 */
@Component
class AiJobsAtStartup {
    private final AiJobs jobs;

    AiJobsAtStartup(AiJobs jobs) {
        this.jobs = jobs;
    }

    @Async
    @EventListener(ApplicationReadyEvent.class)
    void afterStartup() {
        jobs.scan();
        jobs.alerts();
    }
}
