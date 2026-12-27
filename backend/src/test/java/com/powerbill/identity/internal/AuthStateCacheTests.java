package com.powerbill.identity.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import com.powerbill.common.RedisContinuity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Redis caching of the per-request authentication checks, including every fallback to PostgreSQL. */
@ExtendWith(MockitoExtension.class)
class AuthStateCacheTests {
    private static final UUID USER = UUID.randomUUID();
    private static final String USER_KEY = "gridiq:auth:state:" + USER;
    private static final AuthStateCache.State STATE = new AuthStateCache.State("ACTIVE", "CUSTOMER", 3, false);

    @Mock StringRedisTemplate redis;
    @Mock ValueOperations<String, String> values;
    @Mock RedisContinuity continuity;
    AuthStateCache cache;

    @BeforeEach
    void setUp() {
        cache = new AuthStateCache(redis, continuity);
        lenient().when(continuity.hasLasted(any())).thenReturn(true);
    }

    @Test
    void aCachedStateIsServedWithoutLoading() {
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(USER_KEY)).thenReturn("ACTIVE|CUSTOMER|3|false");

        assertThat(cache.user(USER, () -> {
            throw new AssertionError("loader must not run");
        })).contains(STATE);
    }

    @Test
    void aMissOrAnUnreadableEntryLoadsTheStateAndCachesIt() {
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(USER_KEY)).thenReturn(null, "garbage", "ACTIVE|CUSTOMER|three|false");

        for (int i = 0; i < 3; i++) {
            assertThat(cache.user(USER, () -> Optional.of(STATE))).contains(STATE);
        }
        verify(values, times(3)).set(USER_KEY, "ACTIVE|CUSTOMER|3|false", Duration.ofSeconds(60));
    }

    @Test
    void anUnknownUserIsNotCached() {
        when(redis.opsForValue()).thenReturn(values);

        assertThat(cache.user(USER, Optional::empty)).isEmpty();
        verify(values, never()).set(anyString(), anyString(), org.mockito.ArgumentMatchers.any(Duration.class));
    }

    @Test
    void aRedisFailureFallsBackToTheLoader() {
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenThrow(new QueryTimeoutException("redis is down"));

        assertThat(cache.user(USER, () -> Optional.of(STATE))).contains(STATE);
        assertThat(cache.familyActive(UUID.randomUUID(), () -> true)).isTrue();
        verify(values, never()).set(anyString(), anyString(), org.mockito.ArgumentMatchers.any(Duration.class));
    }

    @Test
    void aFailedCacheWriteStillReturnsTheLoadedState() {
        when(redis.opsForValue()).thenReturn(values);
        doThrow(new QueryTimeoutException("redis is down")).when(values)
                .set(USER_KEY, "ACTIVE|CUSTOMER|3|false", Duration.ofSeconds(60));

        assertThat(cache.user(USER, () -> Optional.of(STATE))).contains(STATE);
    }

    @Test
    void onlyActiveFamiliesAreCached() {
        UUID cached = UUID.randomUUID();
        UUID active = UUID.randomUUID();
        UUID ended = UUID.randomUUID();
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenAnswer(call ->
                call.getArgument(0).equals("gridiq:auth:family:" + cached) ? "1" : null);

        assertThat(cache.familyActive(cached, () -> false)).isTrue();
        assertThat(cache.familyActive(active, () -> true)).isTrue();
        assertThat(cache.familyActive(ended, () -> false)).isFalse();

        verify(values).set("gridiq:auth:family:" + active, "1", Duration.ofSeconds(60));
        verify(values, never()).set("gridiq:auth:family:" + ended, "1", Duration.ofSeconds(60));
    }

    @Test
    void evictionOutsideATransactionDeletesOnce() {
        cache.evictUser(USER);

        verify(redis).delete(USER_KEY);
    }

    @Test
    void evictionInsideATransactionDeletesAgainAfterCommit() {
        UUID family = UUID.randomUUID();
        TransactionSynchronizationManager.initSynchronization();
        try {
            cache.evictFamily(family);
            verify(redis).delete("gridiq:auth:family:" + family);

            TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
            verify(redis, times(2)).delete("gridiq:auth:family:" + family);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void aRevokedFamilyIsDroppedEvenWhenRedisFails() {
        UUID family = UUID.randomUUID();
        when(redis.delete("gridiq:auth:family:" + family)).thenThrow(new QueryTimeoutException("redis is down"));

        cache.evictFamily(family);

        verify(redis).delete("gridiq:auth:family:" + family);
    }

    @Test
    void entriesAreNeitherUsedNorWrittenUntilTheConnectionHasOutlastedThem() {
        UUID family = UUID.randomUUID();
        when(continuity.hasLasted(argThat(wait -> wait.compareTo(Duration.ofSeconds(60)) > 0))).thenReturn(false);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenReturn("1");

        assertThat(cache.familyActive(family, () -> false)).isFalse();
        assertThat(cache.familyActive(family, () -> true)).isTrue();
        verify(values, never()).set(anyString(), anyString(), any(Duration.class));
    }

    @Test
    void anEvictionRedisRefusesOnAWorkingConnectionAlsoEndsTrustInTheEntry() {
        UUID family = UUID.randomUUID();
        when(redis.delete("gridiq:auth:family:" + family)).thenThrow(new QueryTimeoutException("redis is read-only"));

        cache.evictFamily(family);

        verify(continuity).restart();
    }

    @Test
    void theScheduledRetryRepeatsMissedEvictionsAndToleratesAnOutage() {
        cache.retryMissedEvictions();
        verify(redis, never()).delete(org.mockito.ArgumentMatchers.<String>anyCollection());

        when(redis.delete(USER_KEY)).thenThrow(new QueryTimeoutException("redis is down"));
        when(redis.delete(Set.of(USER_KEY))).thenThrow(new QueryTimeoutException("redis is still down")).thenReturn(1L);
        cache.evictUser(USER);
        for (int i = 0; i < 3; i++) {
            cache.retryMissedEvictions();
        }
        verify(redis, times(2)).delete(Set.of(USER_KEY));
    }

    @Test
    void statesRoundTripThroughTheirCacheEncoding() {
        var demo = new AuthStateCache.State("DISABLED", "SUPER_ADMIN", 12, true);

        assertThat(AuthStateCache.State.decode(demo.encode())).contains(demo);
        assertThat(AuthStateCache.State.decode("ACTIVE|CUSTOMER|1")).isEmpty();
    }
}
