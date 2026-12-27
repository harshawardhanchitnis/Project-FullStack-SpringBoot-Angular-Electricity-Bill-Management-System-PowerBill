package com.powerbill.identity.internal;

import java.time.Duration;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
class SessionRevocations {
    private static final Logger LOG = LoggerFactory.getLogger(SessionRevocations.class);
    private final StringRedisTemplate redis;

    SessionRevocations(StringRedisTemplate redis) {
        this.redis = redis;
    }

    boolean contains(UUID family) {
        try {
            return Boolean.TRUE.equals(redis.hasKey(key(family)));
        } catch (org.springframework.dao.DataAccessException error) {
            return false; // JWT validation also checks the authoritative PostgreSQL state.
        }
    }

    /**
     * Lists the family once the surrounding transaction commits, so a rollback revokes nothing. Not an application
     * event: Spring Modulith would record its completion in a new transaction while the request still holds its own
     * connection, and enough simultaneous sign-outs would then wait for each other until the pool times out.
     */
    void remember(UUID family) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            write(family);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                write(family);
            }
        });
    }

    private void write(UUID family) {
        try {
            redis.opsForValue().set(key(family), "1", Duration.ofDays(7));
        } catch (org.springframework.dao.DataAccessException error) {
            LOG.warn("Redis was unavailable while caching a committed session revocation.");
        }
    }

    private String key(UUID family) {
        return "gridiq:auth:revoked:" + family;
    }
}
