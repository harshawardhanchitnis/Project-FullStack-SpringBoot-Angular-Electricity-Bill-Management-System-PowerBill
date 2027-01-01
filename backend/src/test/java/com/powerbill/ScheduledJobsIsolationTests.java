package com.powerbill;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.task.TaskSchedulingAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

/** Timed jobs do not wait for each other. Uses the scheduler settings from the application's own application.yml. */
class ScheduledJobsIsolationTests {
    /** Every timed job except the SSE heartbeat, which is the shortest interval and the first to suffer. */
    private static final int LONG_JOBS = 7;

    @Test
    void aQuickJobKeepsItsPaceWhileEveryOtherJobIsStillRunning() {
        new ApplicationContextRunner().withInitializer(new ConfigDataApplicationContextInitializer())
                .withConfiguration(AutoConfigurations.of(TaskSchedulingAutoConfiguration.class))
                .withUserConfiguration(Jobs.class).run(context -> {
                    var jobs = context.getBean(Jobs.class);
                    try {
                        assertThat(jobs.longJobsStarted.await(5, TimeUnit.SECONDS))
                                .as("the long jobs run side by side").isTrue();
                        var ticks = new CountDownLatch(3);
                        jobs.ticks = ticks;
                        assertThat(ticks.await(5, TimeUnit.SECONDS)).as("the quick job still runs").isTrue();
                    } finally {
                        jobs.finish.countDown();
                    }
                });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    static class Jobs implements SchedulingConfigurer {
        final CountDownLatch longJobsStarted = new CountDownLatch(LONG_JOBS);
        final CountDownLatch finish = new CountDownLatch(1);
        volatile CountDownLatch ticks = new CountDownLatch(0);

        @Override
        public void configureTasks(ScheduledTaskRegistrar registrar) {
            for (int job = 0; job < LONG_JOBS; job++) {
                registrar.addFixedDelayTask(this::runUntilFinished, Duration.ofHours(1));
            }
            registrar.addFixedRateTask(() -> ticks.countDown(), Duration.ofMillis(20));
        }

        private void runUntilFinished() {
            longJobsStarted.countDown();
            try {
                finish.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
