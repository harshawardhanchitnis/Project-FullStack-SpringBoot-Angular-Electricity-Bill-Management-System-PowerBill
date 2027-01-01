package com.powerbill.common;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import io.lettuce.core.ClientOptions.DisconnectedBehavior;
import io.lettuce.core.resource.Delay;
import org.springframework.boot.data.redis.autoconfigure.ClientResourcesBuilderCustomizer;
import org.springframework.boot.data.redis.autoconfigure.LettuceClientOptionsBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

/**
 * Makes a lost Redis connection cheap. By default Lettuce queues commands while it is disconnected, so each one holds
 * its request thread for the whole command timeout before the caller falls back to PostgreSQL. Both settings add to
 * the options and client resources that Spring Boot builds and closes. {@link RedisContinuity} then tells when
 * entries that survived an outage may be used again.
 */
@Configuration(proxyBeanMethods = false)
class RedisOutages {

    /** Commands fail at once while the connection is down; the caller's fallback, or its 503, follows immediately. */
    @Bean
    LettuceClientOptionsBuilderCustomizer rejectCommandsWhileDisconnected() {
        return options -> options.disconnectedBehavior(DisconnectedBehavior.REJECT_COMMANDS);
    }

    @Bean
    RedisContinuity redisContinuity(LettuceConnectionFactory redis) {
        return new RedisContinuity(redis, System::nanoTime);
    }

    /** Lettuce backs off to 30 seconds between attempts; one second brings the caches back soon after Redis. */
    @Bean
    ClientResourcesBuilderCustomizer reconnectWithinASecond() {
        return resources -> resources.reconnectDelay(
                Delay.exponential(Duration.ZERO, Duration.ofSeconds(1), 2, TimeUnit.MILLISECONDS));
    }
}
