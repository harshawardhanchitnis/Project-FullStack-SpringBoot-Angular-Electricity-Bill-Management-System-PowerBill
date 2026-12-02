package com.powerbill.common;

import java.time.Duration;

import io.github.bucket4j.distributed.ExpirationAfterWriteStrategy;
import io.github.bucket4j.distributed.proxy.ProxyManager;
import io.github.bucket4j.redis.lettuce.Bucket4jLettuce;
import io.lettuce.core.RedisClient;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

/**
 * Bucket4j token buckets in Redis, connected on first use rather than at startup. The Core API therefore starts while
 * Redis is down; until Redis answers, callers get the exception and fail closed (the throttles answer 503), and the
 * buckets connect as soon as Redis is back, without a restart. If the connection factory is restarted and hands out a
 * new client, the buckets are rebuilt on it instead of using the closed one.
 */
public final class LazyRedisBuckets {
    private final LettuceConnectionFactory redis;
    private final Duration window;
    private volatile Built built;

    public LazyRedisBuckets(LettuceConnectionFactory redis, Duration window) {
        this.redis = redis;
        this.window = window;
    }

    /** The proxy manager for the factory's current client, connecting to Redis if needed. */
    public ProxyManager<byte[]> get() {
        if (!(redis.getNativeClient() instanceof RedisClient client)) {
            throw new IllegalStateException("Rate limiting requires a standalone Redis client.");
        }
        Built current = built;
        if (current != null && current.client() == client) {
            return current.buckets();
        }
        synchronized (this) {
            if (built == null || built.client() != client) {
                built = new Built(client, Bucket4jLettuce.casBasedBuilder(client)
                        .expirationAfterWrite(ExpirationAfterWriteStrategy.basedOnTimeForRefillingBucketUpToMax(window))
                        .build());
            }
            return built.buckets();
        }
    }

    private record Built(RedisClient client, ProxyManager<byte[]> buckets) {}
}
