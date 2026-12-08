package com.powerbill.analytics.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The ML service client against a local stub server: when it is switched off, which key and correlation headers it
 * sends, and how a failing or unreachable service degrades to an empty result.
 */
class MlClientTests {
    private final List<Map<String, String>> requests = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private String url;

    @BeforeEach
    void startStubServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            requests.add(Map.of("path", exchange.getRequestURI().getPath(),
                    "key", String.valueOf(exchange.getRequestHeaders().getFirst("X-Internal-Api-Key")),
                    "request", String.valueOf(exchange.getRequestHeaders().getFirst("X-Request-Id")),
                    "body", new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            boolean broken = exchange.getRequestURI().getPath().endsWith("/broken");
            byte[] body = (broken ? "{\"detail\":\"boom\"}" : "{\"answer\":\"ok\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(broken ? 500 : 200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        url = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopStubServer() {
        server.stop(0);
    }

    @Test
    void aDisabledClientNeverCallsTheService() {
        var client = new MlClient(false, url, "configured-key", "", Duration.ofSeconds(5));

        assertThat(client.enabled()).isFalse();
        assertThat(client.post("/ml/v1/forecast", Map.of(), "corr")).isEmpty();
        assertThat(requests).isEmpty();
    }

    @Test
    void aClientWithoutAnyKeyIsDisabled() {
        var client = new MlClient(true, url, "  ", "  ", Duration.ofSeconds(5));

        assertThat(client.enabled()).isFalse();
        assertThat(client.post("/ml/v1/forecast", Map.of(), "corr")).isEmpty();
        assertThat(requests).isEmpty();
    }

    @Test
    void theConfiguredKeyWinsAndTheCorrelationIdIsForwarded() {
        var client = new MlClient(true, url, " configured-key ", "generated-key", Duration.ofSeconds(5));

        var response = client.post("/ml/v1/copilot/respond", Map.of("message", "hi"), "corr-123");

        assertThat(response).hasValueSatisfying(json -> assertThat(json.path("answer").asText()).isEqualTo("ok"));
        assertThat(requests).singleElement().satisfies(request -> {
            assertThat(request).containsEntry("path", "/ml/v1/copilot/respond");
            assertThat(request).containsEntry("key", "configured-key");
            assertThat(request).containsEntry("request", "corr-123");
            assertThat(request.get("body")).contains("\"message\":\"hi\"");
        });
    }

    @Test
    void theGeneratedKeyIsUsedWhenNoneIsConfiguredAndAMissingCorrelationIdGetsTheDefault() {
        var client = new MlClient(true, url, "", " generated-key ", Duration.ofSeconds(5));

        assertThat(client.enabled()).isTrue();
        assertThat(client.post("/ml/v1/forecast", Map.of("meterId", "m-1"), null)).isPresent();
        assertThat(requests).singleElement().satisfies(request -> {
            assertThat(request).containsEntry("key", "generated-key");
            assertThat(request).containsEntry("request", "gridiq-core");
        });
    }

    @Test
    void aServerErrorDegradesToAnEmptyResult() {
        var client = new MlClient(true, url, "configured-key", "", Duration.ofSeconds(5));

        assertThat(client.post("/ml/v1/anomalies/broken", Map.of(), "corr")).isEmpty();
        assertThat(requests).hasSize(1);
    }

    @Test
    void anUnreachableServiceDegradesToAnEmptyResult() throws IOException {
        int closedPort;
        try (var socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closedPort = socket.getLocalPort();
        }
        var client = new MlClient(true, "http://127.0.0.1:" + closedPort, "configured-key", "", Duration.ofSeconds(5));

        assertThat(client.post("/ml/v1/forecast", Map.of(), "corr")).isEmpty();
        assertThat(client.post("/ml/v1/copilot/respond", Map.of(), "corr")).isEmpty();
    }
}
