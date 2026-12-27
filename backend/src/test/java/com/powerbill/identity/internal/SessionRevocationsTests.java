package com.powerbill.identity.internal;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

/** A revoked session family reaches Redis only after its transaction commits, whatever state Redis is in. */
@ExtendWith(MockitoExtension.class)
class SessionRevocationsTests {
    private static final UUID FAMILY = UUID.randomUUID();
    private static final String KEY = "gridiq:auth:revoked:" + FAMILY;

    @Mock StringRedisTemplate redis;
    @Mock ValueOperations<String, String> values;
    final TransactionTemplate transaction = new TransactionTemplate(transactions());
    SessionRevocations revocations;

    @BeforeEach
    void setUp() {
        revocations = new SessionRevocations(redis);
    }

    @Test
    void aCommittedRevocationIsListedForSevenDays() {
        when(redis.opsForValue()).thenReturn(values);

        transaction.executeWithoutResult(status -> {
            revocations.remember(FAMILY);
            verifyNoInteractions(redis);
        });

        verify(values).set(KEY, "1", Duration.ofDays(7));
    }

    @Test
    void aRolledBackRevocationIsNeverListed() {
        transaction.executeWithoutResult(status -> {
            revocations.remember(FAMILY);
            status.setRollbackOnly();
        });

        verifyNoInteractions(redis);
    }

    @Test
    void aRedisFailureDoesNotFailTheCommittedSignOut() {
        when(redis.opsForValue()).thenReturn(values);
        doThrow(new QueryTimeoutException("redis is down")).when(values).set(KEY, "1", Duration.ofDays(7));

        assertThatCode(() -> transaction.executeWithoutResult(status -> revocations.remember(FAMILY)))
                .doesNotThrowAnyException();
    }

    /** Runs the synchronizations of a real transaction without a database. */
    private static PlatformTransactionManager transactions() {
        return new AbstractPlatformTransactionManager() {
            @Override
            protected Object doGetTransaction() {
                return new Object();
            }

            @Override
            protected void doBegin(Object transaction, TransactionDefinition definition) {}

            @Override
            protected void doCommit(DefaultTransactionStatus status) {}

            @Override
            protected void doRollback(DefaultTransactionStatus status) {}
        };
    }
}
