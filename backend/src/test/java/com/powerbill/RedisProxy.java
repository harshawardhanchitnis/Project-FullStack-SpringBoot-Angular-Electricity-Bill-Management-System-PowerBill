package com.powerbill;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.Closeable;
import java.io.IOException;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Forwards one local port to Redis. During an outage it closes every connection and the port refuses new ones, as
 * when Redis stops (accepting and then dropping them would make Lettuce fail its queued commands early). The port
 * stays bound without listening meanwhile, so nothing else takes it.
 */
public final class RedisProxy {
    static final DockerImageName IMAGE = DockerImageName
            .parse("redis:7.2-alpine@sha256:2f66de68111e64c3927859f158f8e666066dae2b97d9f82770a6f37a5aa1c335");

    /** A Redis of the caller's own; Testcontainers removes it when the test run ends. */
    public static GenericContainer<?> startRedis() {
        var redis = new GenericContainer<>(IMAGE).withExposedPorts(6379);
        redis.start();
        return redis;
    }

    private final String host;
    private final int redisPort;
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private InetSocketAddress address = new InetSocketAddress("127.0.0.1", 0);
    private ServerSocket listener;
    private Socket reservation;

    public RedisProxy(GenericContainer<?> redis) {
        this.host = redis.getHost();
        this.redisPort = redis.getMappedPort(6379);
        try {
            listen();
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }

    public int port() {
        return address.getPort();
    }

    public void cut() throws Exception {
        listener.close();
        sockets.forEach(this::close);
        await("the port to be reserved", () -> {
            reservation = new Socket();
            reservation.setReuseAddress(true);
            return bound(() -> reservation.bind(address), reservation);
        });
    }

    public void restore() throws Exception {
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

    public static void await(String what, Callable<Boolean> condition) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!condition.call()) {
            assertThat(System.nanoTime()).as("Timed out waiting for " + what).isLessThan(deadline);
            Thread.sleep(50);
        }
    }
}
