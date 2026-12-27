package com.powerbill.identity.internal;

import static com.powerbill.RedisProxy.await;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.powerbill.RedisProxy;
import com.powerbill.common.RedisContinuity;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.ClientOptions.DisconnectedBehavior;
import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.DefaultClientResources;
import io.lettuce.core.resource.Delay;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;

/**
 * Two servers share one Redis, each over its own connection. A session that ends on server A while Redis is away must
 * be refused by both servers from the moment Redis returns, although its cached entries survived.
 */
class AuthStateCacheOutageTests {
    private static final GenericContainer<?> REDIS = RedisProxy.startRedis();
    private static final RedisProxy TO_A = new RedisProxy(REDIS);
    private static final RedisProxy TO_B = new RedisProxy(REDIS);

    private final UUID user = UUID.randomUUID();
    private final UUID family = UUID.randomUUID();
    private final List<Server> servers = new ArrayList<>();
    /** What PostgreSQL says, and how often it was asked. */
    private boolean ended;
    private int databaseReads;
    private Server a;
    private Server b;

    @BeforeEach
    void bothServersUseTheCachedSession() {
        a = new Server(TO_A);
        b = new Server(TO_B);
        a.settle();
        b.settle();
        assertThat(a.accepts()).isTrue();
        assertThat(databaseReads).isEqualTo(2);
        assertThat(a.accepts()).isTrue();
        assertThat(b.accepts()).isTrue();
        assertThat(databaseReads).isEqualTo(2);
    }

    @AfterEach
    void close() throws Exception {
        servers.forEach(Server::close);
        TO_A.restore();
        TO_B.restore();
    }

    @Test
    void aSessionEndedDuringALongOutageIsRefusedByBothServers() throws Exception {
        cutBoth();
        a.endSession();
        Thread.sleep(2_500); // longer than a queued command would wait
        TO_A.restore();
        TO_B.restore();

        assertRefusedOnReturn(b);
        assertRefusedOnReturn(a);
    }

    @Test
    void aSessionEndedDuringAShortOutageIsRefusedByBothServers() throws Exception {
        cutBoth();
        a.endSession();
        TO_A.restore();
        TO_B.restore();

        assertRefusedOnReturn(b);
        assertRefusedOnReturn(a);
    }

    @Test
    void aServerRestartedDuringTheOutageRefusesTheSessionToo() throws Exception {
        cutBoth();
        a.endSession();
        a.close(); // and with it the evictions it would have repeated
        TO_A.restore();
        TO_B.restore();

        assertRefusedOnReturn(new Server(TO_A));
        assertRefusedOnReturn(b);
    }

    @Test
    void aServerCutOffAloneEvictsForTheOthersWhenItReturns() throws Exception {
        TO_A.cut();
        await("server A to notice", () -> !a.reachesRedis());
        a.endSession();
        assertThat(a.accepts()).isFalse();

        TO_A.restore();
        await("the eviction to be repeated", () -> {
            a.cache.retryMissedEvictions();
            assertThat(a.accepts()).isFalse();
            return !stillCached();
        });
        assertThat(b.accepts()).isFalse();
    }

    @Test
    void cachingResumesOnceTheConnectionHasOutlastedTheOldEntries() throws Exception {
        cutBoth();
        TO_A.restore();
        TO_B.restore();
        await("both servers to reconnect", () -> a.reachesRedis() && b.reachesRedis());
        databaseReads = 0;
        assertThat(a.accepts()).isTrue();
        assertThat(b.accepts()).isTrue();
        assertThat(databaseReads).isEqualTo(4);

        a.settle();
        b.settle();
        assertThat(a.accepts()).isTrue();
        assertThat(b.accepts()).isTrue();
        assertThat(databaseReads).isEqualTo(4);
    }

    /** Server B is idle meanwhile, so it learns of the outage from its connection alone. */
    private void cutBoth() throws Exception {
        TO_A.cut();
        TO_B.cut();
        await("server A to notice", () -> !a.reachesRedis());
    }

    /** Asks from before the server is connected until Redis has answered it, with the old entries still there. */
    private void assertRefusedOnReturn(Server server) throws Exception {
        await("the server to reconnect", () -> {
            assertThat(server.accepts()).isFalse();
            return server.reachesRedis();
        });
        assertThat(stillCached()).isTrue();
        assertThat(server.accepts()).isFalse();
    }

    private boolean stillCached() throws Exception {
        return REDIS.execInContainer("redis-cli", "EXISTS", "gridiq:auth:state:" + user, "gridiq:auth:family:" + family)
                .getStdout().trim().equals("2");
    }

    /** The cache and Redis client of one application instance, set up as {@code RedisOutages} does. */
    private final class Server {
        private volatile long skipped; // also read by the event loop when it opens a channel
        private final ClientResources resources;
        private final LettuceConnectionFactory connections;
        private final StringRedisTemplate redis;
        private final RedisContinuity continuity;
        private final AuthStateCache cache;

        Server(RedisProxy proxy) {
            resources = DefaultClientResources.builder().reconnectDelay(Delay.constant(Duration.ofMillis(50))).build();
            connections = new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", proxy.port()),
                    LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(2)).clientResources(resources)
                            .clientOptions(ClientOptions.builder()
                                    .disconnectedBehavior(DisconnectedBehavior.REJECT_COMMANDS).build()).build());
            connections.afterPropertiesSet();
            connections.start();
            redis = new StringRedisTemplate(connections);
            continuity = new RedisContinuity(connections, () -> System.nanoTime() + skipped);
            cache = new AuthStateCache(redis, continuity);
            servers.add(this);
        }

        /** Connects, then skips the minute in which older entries expire. */
        void settle() {
            continuity.hasLasted(Duration.ZERO);
            skipped += Duration.ofSeconds(66).toNanos();
        }

        boolean reachesRedis() {
            try {
                redis.hasKey("any");
                return true;
            } catch (DataAccessException error) {
                return false;
            }
        }

        /** Both checks, as access-token validation makes them. */
        boolean accepts() {
            boolean state = cache.user(user, () -> {
                databaseReads++;
                return Optional.of(new AuthStateCache.State("ACTIVE", "CUSTOMER", ended ? 2 : 1, false));
            }).filter(current -> current.sessionVersion() == 1).isPresent();
            boolean active = cache.familyActive(family, () -> {
                databaseReads++;
                return !ended;
            });
            assertThat(active).isEqualTo(state);
            return active;
        }

        void endSession() {
            ended = true;
            cache.evictUser(user);
            cache.evictFamily(family);
        }

        void close() {
            connections.destroy();
            resources.shutdown(0, 1, TimeUnit.SECONDS).awaitUninterruptibly();
        }
    }
}
