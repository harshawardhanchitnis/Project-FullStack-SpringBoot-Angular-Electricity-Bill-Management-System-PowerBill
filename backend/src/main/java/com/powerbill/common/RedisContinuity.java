package com.powerbill.common;

import java.time.Duration;
import java.util.function.LongSupplier;

import io.lettuce.core.RedisChannelHandler;
import io.lettuce.core.RedisConnectionStateListener;
import io.lettuce.core.api.StatefulConnection;
import io.lettuce.core.api.async.RedisAsyncCommands;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

/**
 * How long the shared Redis connection, which carries every cache command, has been up without a break. An instance
 * that was cut off, or has just started, cannot know which deletions Redis missed, so it must not rely on entries
 * written before then. The subscription and the rate limiters have connections of their own, which do not count.
 * <p>
 * Ask after reading, not before. Lettuce reports a reconnection in the same event-loop step that opens the connection
 * to commands, so before it can handle any reply; whoever holds a value read after a break also sees that break.
 */
public final class RedisContinuity implements RedisConnectionStateListener {
    private final LettuceConnectionFactory redis;
    private final LongSupplier nanoTime;
    private volatile StatefulConnection<?, ?> watched;
    private volatile long since;

    public RedisContinuity(LettuceConnectionFactory redis, LongSupplier nanoTime) {
        this.redis = redis;
        this.nanoTime = nanoTime;
    }

    public boolean hasLasted(Duration duration) {
        watchSharedConnection();
        return nanoTime.getAsLong() - since > duration.toNanos();
    }

    /** Counts from now on, also for a caller whose deletion Redis refused on a working connection. */
    public void restart() {
        since = nanoTime.getAsLong();
    }

    @Override
    public void onRedisConnected(RedisChannelHandler<?, ?> connection) {
        restart();
    }

    /** The factory opens the connection on first use, and a new one if it is itself restarted. */
    private void watchSharedConnection() {
        StatefulConnection<?, ?> shared;
        try (var connection = redis.getConnection()) {
            shared = ((RedisAsyncCommands<?, ?>) connection.getNativeConnection()).getStatefulConnection();
        }
        if (shared != watched) {
            synchronized (this) {
                if (shared != watched) {
                    shared.addListener(this);
                    restart();
                    watched = shared;
                }
            }
        }
    }
}
