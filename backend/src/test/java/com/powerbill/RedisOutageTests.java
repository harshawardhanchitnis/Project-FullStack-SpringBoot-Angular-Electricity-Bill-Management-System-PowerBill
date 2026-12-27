package com.powerbill;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.Closeable;
import java.io.IOException;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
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
    private static final GenericContainer<?> OWN_REDIS =
            new GenericContainer<>(REDIS.getDockerImageName()).withExposedPorts(6379);
    private static final Proxy PROXY;

    static {
        OWN_REDIS.start();
        PROXY = new Proxy(OWN_REDIS.getHost(), OWN_REDIS.getMappedPort(6379));
    }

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
        var profile = call("GET", "/auth/me", null, token, null);
        assertThat(profile.statusCode()).isEqualTo(200);
        String cachedState = "gridiq:auth:state:" + json(profile).path("id").asText();
        assertThat(inRedis(cachedState)).isTrue();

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
        assertThat(inRedis(cachedState)).isTrue();
        await("the rate limiter to reconnect",
                () -> call("POST", "/auth/login", credentials, null, null).statusCode() == 200);
    }

    @Test
    void aSessionEndedDuringAnOutageStaysEndedAfterIt() throws Exception {
        String email = "redis-outage-logout@example.test";
        registerVerified(email, "9876500022");
        var session = login(email, CUSTOMER_PASSWORD);
        String token = token(session);
        assertThat(call("GET", "/auth/me", null, token, null).statusCode()).isEqualTo(200);
        String claims = new String(Base64.getUrlDecoder().decode(token.split("\\.")[1]));
        String cachedFamily = "gridiq:auth:family:" + json.readTree(claims).path("sid").asText();

        cutRedis();
        assertThat(call("POST", "/auth/logout", null, null, cookie(session)).statusCode()).isEqualTo(204);
        assertThat(call("GET", "/auth/me", null, token, null).statusCode()).isEqualTo(401);
        // Redis missed the logout and still lists the session as active, which must not count once it is back.
        assertThat(inRedis(cachedFamily)).isTrue();

        restoreRedis();
        assertThat(call("GET", "/auth/me", null, token, null).statusCode()).isEqualTo(401);
        assertThat(inRedis(cachedFamily)).isFalse();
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

    private static void await(String what, Callable<Boolean> condition) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!condition.call()) {
            assertThat(System.nanoTime()).as("Timed out waiting for " + what).isLessThan(deadline);
            Thread.sleep(50);
        }
    }

    /**
     * Forwards one local port to Redis. During an outage it closes every connection and the port refuses new ones, as
     * when Redis stops (accepting and then dropping them would make Lettuce fail its queued commands early). The port
     * stays bound without listening meanwhile, so nothing else takes it.
     */
    private static final class Proxy {
        private final String host;
        private final int redisPort;
        private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
        private InetSocketAddress address = new InetSocketAddress("127.0.0.1", 0);
        private ServerSocket listener;
        private Socket reservation;

        Proxy(String host, int redisPort) {
            this.host = host;
            this.redisPort = redisPort;
            try {
                listen();
            } catch (Exception error) {
                throw new IllegalStateException(error);
            }
        }

        int port() {
            return address.getPort();
        }

        void cut() throws Exception {
            listener.close();
            sockets.forEach(this::close);
            await("the port to be reserved", () -> {
                reservation = new Socket();
                reservation.setReuseAddress(true);
                return bound(() -> reservation.bind(address), reservation);
            });
        }

        void restore() throws Exception {
            if (reservation != null) {
                reservation.close();
                reservation = null;
                listen();
            }
        }

        private void listen() throws Exception {
            await("the port to be free", () -> {
                listener = new ServerSocket();
                listener.setReuseAddress(true);
                return bound(() -> listener.bind(address), listener);
            });
            address = new InetSocketAddress("127.0.0.1", listener.getLocalPort());
            ServerSocket current = listener;
            Thread.startVirtualThread(() -> {
                while (!current.isClosed()) {
                    try {
                        forward(current, current.accept());
                    } catch (IOException error) {
                        // The outage began, or this connection failed and the client tries again.
                    }
                }
            });
        }

        private void forward(ServerSocket current, Socket client) throws IOException {
            sockets.add(client);
            Socket server = new Socket(host, redisPort);
            sockets.add(server);
            Thread.startVirtualThread(() -> copy(client, server));
            Thread.startVirtualThread(() -> copy(server, client));
            if (current.isClosed()) { // cut while connecting
                close(client);
                close(server);
            }
        }

        /** Closed connections can hold the port for a moment, so a failed bind is tried again. */
        private static boolean bound(Bind bind, Closeable socket) throws IOException {
            try {
                bind.run();
                return true;
            } catch (BindException error) {
                socket.close();
                return false;
            }
        }

        private void copy(Socket from, Socket to) {
            try {
                from.getInputStream().transferTo(to.getOutputStream());
            } catch (IOException error) {
                // Either side closed.
            } finally {
                close(from);
                close(to);
            }
        }

        private void close(Socket socket) {
            sockets.remove(socket);
            try {
                socket.close();
            } catch (IOException error) {
                // Already closed.
            }
        }

        private interface Bind {
            void run() throws IOException;
        }
    }
}
