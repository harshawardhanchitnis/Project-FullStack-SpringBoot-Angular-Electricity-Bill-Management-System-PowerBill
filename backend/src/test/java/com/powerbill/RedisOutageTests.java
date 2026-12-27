package com.powerbill;

import static com.powerbill.RedisProxy.await;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;

/**
 * Cuts the Core API off from its Redis and checks that requests carry on from PostgreSQL without waiting for command
 * timeouts, that ended sessions stay ended, and that everything recovers. This suite has its own Redis, reached
 * through a proxy: the address stays the same across an outage, and the data survives it, as it does with the
 * append-only file in docker-compose.yml.
 */
class RedisOutageTests extends IntegrationTestSupport {
    /** One command timeout ({@code spring.data.redis.timeout}): the least a single queued command would cost. */
    private static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(2);
    private static final GenericContainer<?> OWN_REDIS = RedisProxy.startRedis();
    private static final RedisProxy PROXY = new RedisProxy(OWN_REDIS);

    @DynamicPropertySource
    static void ownRedis(DynamicPropertyRegistry config) {
        config.add("spring.data.redis.url", () -> "redis://127.0.0.1:" + PROXY.port()); // wins over host and port
    }

    @Autowired StringRedisTemplate redis;
    @Autowired RedisMessageListenerContainer notificationListener;

    @AfterEach
    void reconnect() throws Exception {
        restoreRedis();
    }

    @Test
    void requestsFallBackAtOnceAndCachingResumesAfterwards() throws Exception {
        String email = "redis-outage@example.test";
        String token = registerVerified(email, "9876500021");
        String cachedState = "gridiq:auth:state:" + json(call("GET", "/auth/me", null, token, null)).path("id").asText();
        cacheThroughARequest(token, cachedState);

        cutRedis();
        // Each request makes three Redis commands, so all fifteen together must beat a single timeout.
        long started = System.nanoTime();
        for (int i = 0; i < 5; i++) {
            var answer = call("GET", "/auth/me", null, token, null);
            assertThat(answer.statusCode()).isEqualTo(200);
            assertThat(json(answer).path("email").asText()).isEqualTo(email);
        }
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(COMMAND_TIMEOUT);

        // The rate limits have no fallback: they still refuse, only sooner.
        started = System.nanoTime();
        var credentials = Map.of("email", email, "password", CUSTOMER_PASSWORD);
        assertThat(call("POST", "/auth/login", credentials, null, null).statusCode()).isEqualTo(503);
        assertThat(call("GET", "/ai/forecast/" + UUID.randomUUID(), null, token, null).statusCode()).isEqualTo(503);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(COMMAND_TIMEOUT);

        restoreRedis();
        redis.delete(cachedState);
        assertThat(call("GET", "/auth/me", null, token, null).statusCode()).isEqualTo(200);
        assertThat(inRedis(cachedState)).isFalse(); // the connection is too young for cached entries
        cacheThroughARequest(token, cachedState);
        await("the rate limiter to reconnect",
                () -> call("POST", "/auth/login", credentials, null, null).statusCode() == 200);

        // The assistant's limiter connects on first use, which says nothing about the connection the cache uses.
        call("GET", "/ai/forecast/" + UUID.randomUUID(), null, token, null);
        assertThat(continuity.hasLasted(Duration.ofMinutes(1))).isTrue();
    }

    @Test
    void aSessionEndedDuringAnOutageStaysEndedAfterIt() throws Exception {
        String email = "redis-outage-logout@example.test";
        registerVerified(email, "9876500022");
        var session = login(email, CUSTOMER_PASSWORD);
        String token = token(session);
        String claims = new String(Base64.getUrlDecoder().decode(token.split("\\.")[1]));
        String cachedFamily = "gridiq:auth:family:" + json.readTree(claims).path("sid").asText();
        cacheThroughARequest(token, cachedFamily);

        cutRedis();
        assertThat(call("POST", "/auth/logout", null, null, cookie(session)).statusCode()).isEqualTo(204);
        assertThat(call("GET", "/auth/me", null, token, null).statusCode()).isEqualTo(401);
        // Redis missed the logout and still lists the session as active, which must not count once it is back.
        assertThat(inRedis(cachedFamily)).isTrue();

        restoreRedis();
        assertThat(call("GET", "/auth/me", null, token, null).statusCode()).isEqualTo(401);
        await("the missed eviction to be repeated", () -> !inRedis(cachedFamily));
    }

    @Test
    void liveNotificationsResubscribeByThemselves() throws Exception {
        var received = new CountDownLatch(1);
        var channel = new ChannelTopic("gridiq:notifications");
        notificationListener.addMessageListener((message, pattern) -> received.countDown(), channel);

        cutRedis();
        restoreRedis();

        // The subscription has its own connection, which may return a moment later than the one that publishes.
        await("the subscription to return", () -> {
            redis.convertAndSend(channel.getTopic(), "{}");
            return received.await(200, TimeUnit.MILLISECONDS);
        });
    }

    private void cacheThroughARequest(String token, String key) throws Exception {
        trustCachedAuthState();
        assertThat(call("GET", "/auth/me", null, token, null).statusCode()).isEqualTo(200);
        assertThat(inRedis(key)).isTrue();
    }

    private void cutRedis() throws Exception {
        PROXY.cut();
        await("the outage to be noticed", () -> !redisAnswers());
    }

    private void restoreRedis() throws Exception {
        PROXY.restore();
        await("Redis to reconnect", this::redisAnswers);
    }

    private boolean redisAnswers() {
        try {
            redis.hasKey("any");
            return true;
        } catch (DataAccessException error) {
            return false;
        }
    }

    /** Asks Redis directly, so it also answers while the Core API is cut off. */
    private static boolean inRedis(String key) throws Exception {
        return OWN_REDIS.execInContainer("redis-cli", "EXISTS", key).getStdout().trim().equals("1");
    }
}
