package com.powerbill.common;

import javax.sql.DataSource;

import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import net.javacrumbs.shedlock.spring.annotation.EnableSchedulerLock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Scheduled jobs annotated with {@code @SchedulerLock} run on one Core API instance at a time. The lock is a row in
 * the {@code shedlock} table timed by the database clock, and it expires on its own if an instance dies mid-job.
 * Each job also holds its lock for a minimum time ({@code lockAtLeastFor}, shorter than its interval): a quick job
 * would otherwise release the lock before a second instance, firing the same tick a moment later, tries to take it,
 * and both would run. Per-instance work, such as SSE heartbeats, stays unlocked.
 */
@Configuration
@EnableSchedulerLock(defaultLockAtMostFor = "PT30M")
class SchedulerLocks {

    @Bean
    LockProvider lockProvider(DataSource dataSource) {
        return new JdbcTemplateLockProvider(JdbcTemplateLockProvider.Configuration.builder()
                .withJdbcTemplate(new JdbcTemplate(dataSource)).withTableName("shedlock").usingDbTime().build());
    }
}
