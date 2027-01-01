package com.powerbill;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.util.ClassUtils;

/** Scheduled jobs run once per tick across instances that share the database. */
class SchedulerLockTests extends IntegrationTestSupport {
    @Autowired ApplicationContext context;

    @Test
    void secondInstanceFiringTheSameTickSkipsTheRun() throws Exception {
        // The checkout expiry sweep only touches checkouts past their expiry, as its own five-minute schedule does.
        // Its run at start-up may still hold the lock, so release it first. (ShedLock remembers that the row exists,
        // so the row is expired rather than deleted.) ShedLock stores the database's UTC wall clock, while now()
        // follows the session time zone, so the expiry is set from ShedLock's own locked_at: now() - 1s would extend
        // the lock by the zone offset wherever the JVM does not run in UTC.
        db.sql("UPDATE shedlock SET lock_until=locked_at WHERE name='payments-expire-checkouts'").update();
        var before = db.sql("SELECT locked_at FROM shedlock WHERE name='payments-expire-checkouts'")
                .query(OffsetDateTime.class).optional();
        Object payments = context.getBean("paymentService");
        Method sweep = ClassUtils.getUserClass(payments).getDeclaredMethod("expireStaleCheckouts");
        sweep.setAccessible(true);

        sweep.invoke(payments);
        Lock first = lock("payments-expire-checkouts");
        // This call really ran and took the lock: a skipped call would have left the old row.
        before.ifPresent(old -> assertThat(first.lockedAt()).isAfter(old));
        // The run finished in milliseconds, yet the lock is still held, so another instance whose timer fires a moment
        // later finds it taken and skips. Calling through the same proxy stands in for that instance.
        assertThat(Duration.between(first.lockedAt(), first.lockUntil())).isGreaterThanOrEqualTo(Duration.ofMinutes(4));
        sweep.invoke(payments);
        assertThat(lock("payments-expire-checkouts").lockedAt()).isEqualTo(first.lockedAt());
    }

    @Test
    void everyLockedJobHoldsItsLockForAMinimumTime() {
        List<String> jobs = new ArrayList<>();
        for (String name : context.getBeanDefinitionNames()) {
            Class<?> type = context.getType(name);
            if (type == null || !type.getName().startsWith("com.powerbill.")) {
                continue;
            }
            for (Method method : ClassUtils.getUserClass(type).getDeclaredMethods()) {
                SchedulerLock lock = method.getAnnotation(SchedulerLock.class);
                if (lock != null) {
                    assertThat(lock.lockAtLeastFor()).as(lock.name()).isNotEmpty();
                    assertThat(Duration.parse(lock.lockAtLeastFor())).as(lock.name())
                            .isLessThanOrEqualTo(Duration.parse(lock.lockAtMostFor()));
                    jobs.add(lock.name());
                }
            }
        }
        assertThat(jobs).containsExactlyInAnyOrder("billing-mark-overdue", "billing-monthly-cycle", "ml-anomaly-scan",
                "ml-budget-watch", "payments-auto-pay-sweep", "payments-expire-checkouts", "support-sla-sweep");
    }

    @Test
    void everyScheduledJobHasItsOwnThreadAndOnlyJobsForTheInstanceItselfRunUnlocked() {
        List<String> scheduled = new ArrayList<>();
        List<String> unlocked = new ArrayList<>();
        for (String name : context.getBeanDefinitionNames()) {
            Class<?> type = context.getType(name);
            if (type == null || !type.getName().startsWith("com.powerbill.")) {
                continue;
            }
            for (Method method : ClassUtils.getUserClass(type).getDeclaredMethods()) {
                if (method.isAnnotationPresent(Scheduled.class)) {
                    scheduled.add(method.getName());
                    if (!method.isAnnotationPresent(SchedulerLock.class)) {
                        unlocked.add(method.getName());
                    }
                }
            }
        }
        // Each instance keeps its own open streams and its own list of evictions that Redis missed.
        assertThat(unlocked).containsExactlyInAnyOrder("heartbeat", "retryMissedEvictions");

        assertThat(context.getBean(ThreadPoolTaskScheduler.class).getScheduledThreadPoolExecutor().getCorePoolSize())
                .as("spring.task.scheduling.pool.size, for jobs %s", scheduled)
                .isGreaterThanOrEqualTo(scheduled.size());
    }

    private Lock lock(String name) {
        return db.sql("SELECT locked_at, lock_until FROM shedlock WHERE name=?").param(name)
                .query((row, index) -> new Lock(row.getObject(1, OffsetDateTime.class),
                        row.getObject(2, OffsetDateTime.class))).single();
    }

    private record Lock(OffsetDateTime lockedAt, OffsetDateTime lockUntil) {}
}
