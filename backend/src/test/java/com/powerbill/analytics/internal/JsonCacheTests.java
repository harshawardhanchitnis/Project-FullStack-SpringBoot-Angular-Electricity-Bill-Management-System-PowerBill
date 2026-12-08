package com.powerbill.analytics.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import tools.jackson.databind.json.JsonMapper;

/** The read-through dashboard cache: hits, misses, and every Redis or JSON failure falling back to computing. */
class JsonCacheTests {
    private static final String KEY = "gridiq:analytics:summary";
    private static final Duration TTL = Duration.ofSeconds(60);

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final JsonCache cache = new JsonCache(redis, JsonMapper.builder().build());
    private final AtomicInteger computed = new AtomicInteger();

    @BeforeEach
    void setUp() {
        when(redis.opsForValue()).thenReturn(values);
    }

    @Test
    void aHitIsReturnedWithoutComputing() {
        when(values.get(KEY)).thenReturn("{\"name\":\"cached\",\"count\":3}");

        assertThat(cache.get("summary", TTL, Summary.class, this::compute)).isEqualTo(new Summary("cached", 3));
        assertThat(computed).hasValue(0);
        verify(values, never()).set(anyString(), anyString(), any(Duration.class));
    }

    @Test
    void aMissIsComputedAndStoredWithItsTtl() {
        assertThat(cache.get("summary", TTL, Summary.class, this::compute)).isEqualTo(new Summary("fresh", 1));

        assertThat(stored()).isEqualTo(new Summary("fresh", 1));
    }

    @Test
    void anUnreadableEntryOrARedisOutageFallsBackToComputing() {
        when(values.get(KEY)).thenReturn("not json", (String) null);
        doThrow(new RedisConnectionFailureException("down")).when(values).set(anyString(), anyString(), any(Duration.class));

        assertThat(cache.get("summary", TTL, Summary.class, this::compute).name()).isEqualTo("fresh");
        when(values.get(KEY)).thenThrow(new RedisConnectionFailureException("down"));
        assertThat(cache.get("summary", TTL, Summary.class, this::compute).name()).isEqualTo("fresh");
        assertThat(computed).hasValue(2);
    }

    @Test
    void readReturnsAnEntryOrNothing() {
        when(values.get(KEY)).thenReturn("{\"name\":\"cached\",\"count\":3}", null, "not json");

        assertThat(cache.read("summary", Summary.class)).contains(new Summary("cached", 3));
        assertThat(cache.read("summary", Summary.class)).isEmpty();
        assertThat(cache.read("summary", Summary.class)).isEmpty();
        when(values.get(KEY)).thenThrow(new RedisConnectionFailureException("down"));
        assertThat(cache.read("summary", Summary.class)).isEmpty();
    }

    @Test
    void putAndEvictIgnoreRedisOutages() {
        cache.put("summary", new Summary("stored", 2), TTL);
        assertThat(stored()).isEqualTo(new Summary("stored", 2));
        cache.evict("summary");
        verify(redis).delete(KEY);

        doThrow(new RedisConnectionFailureException("down")).when(values).set(anyString(), anyString(), any(Duration.class));
        when(redis.delete(anyString())).thenThrow(new RedisConnectionFailureException("down"));
        cache.put("summary", new Summary("stored", 2), TTL);
        cache.evict("summary");
    }

    @Test
    void aGenerationIsZeroWhenUnsetAndMinusOneWhenItCannotBeRead() {
        String key = "gridiq:analytics:generation:consumer:area";
        when(values.get(key)).thenReturn(null, "5", "five");

        assertThat(cache.generation("consumer:area")).isZero();
        assertThat(cache.generation("consumer:area")).isEqualTo(5);
        assertThat(cache.generation("consumer:area")).isEqualTo(-1);
        when(values.get(key)).thenThrow(new RedisConnectionFailureException("down"));
        assertThat(cache.generation("consumer:area")).isEqualTo(-1);
    }

    @Test
    void bumpingAGenerationIncrementsItAndKeepsItForTwoDays() {
        String key = "gridiq:analytics:generation:consumer:area";

        cache.bump("consumer:area");

        verify(values).increment(key);
        verify(redis).expire(key, Duration.ofDays(2));
        when(values.increment(key)).thenThrow(new RedisConnectionFailureException("down"));
        cache.bump("consumer:area");
        verify(redis, times(1)).expire(anyString(), any(Duration.class));
    }

    /** The value written to Redis for the key, read back as JSON. */
    private Summary stored() {
        var json = ArgumentCaptor.forClass(String.class);
        verify(values).set(eq(KEY), json.capture(), eq(TTL));
        return JsonMapper.builder().build().readValue(json.getValue(), Summary.class);
    }

    private Summary compute() {
        computed.incrementAndGet();
        return new Summary("fresh", 1);
    }

    record Summary(String name, int count) {}
}
