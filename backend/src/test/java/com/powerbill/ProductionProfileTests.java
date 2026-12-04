package com.powerbill;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Boots the Core API with only the production profile, the way a deployment runs it, and checks the settings that
 * differ from development: X-Forwarded-For only from the trusted proxy, no payment sandbox, and no metrics on the
 * API port.
 */
@ActiveProfiles(profiles = "prod", inheritProfiles = false)
class ProductionProfileTests extends IntegrationTestSupport {

    @DynamicPropertySource
    static void production(DynamicPropertyRegistry config) {
        // Production refuses to start without a real webhook secret; development generates one.
        config.add("gridiq.payments.webhook-secret", () -> UUID.randomUUID() + "-" + UUID.randomUUID());
        // As in docker-compose.yml: only the Nginx container may forward client addresses, so this test client,
        // which connects over loopback, is an untrusted direct caller.
        config.add("TRUSTED_PROXIES", () -> "10\\.213\\.80\\.2");
    }

    @Test
    void ignoresForwardedForFromAnUntrustedPeer() throws Exception {
        String email = "spoof-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
        var attempt = Map.of("email", email, "password", "not-the-password-123");
        // A caller that reaches the API port directly cannot reset the limiter by sending a new address each time.
        for (int i = 1; i <= 5; i++) {
            var rejected = call("POST", "/auth/login", attempt, null, null, Map.of("X-Forwarded-For", "203.0.113." + i));
            assertThat(rejected.statusCode()).withFailMessage(rejected.body()).isEqualTo(401);
        }
        var limited = call("POST", "/auth/login", attempt, null, null, Map.of("X-Forwarded-For", "203.0.113.99"));
        assertThat(limited.statusCode()).withFailMessage(limited.body()).isEqualTo(429);
    }

    @Test
    void offersNoPaymentSandboxAndNoGatewayToCheckOutWith() throws Exception {
        String email = "prod-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
        var registered = register(email, "203.0.113.20");
        assertThat(registered.statusCode()).withFailMessage(registered.body()).isEqualTo(202);
        var verified = call("POST", "/auth/verify-email", Map.of("token",
                mailToken(email, "Welcome to PowerBill GridIQ"), "password", CUSTOMER_PASSWORD), null, null);
        assertThat(verified.statusCode()).withFailMessage(verified.body()).isEqualTo(204);
        String customer = token(login(email, CUSTOMER_PASSWORD));

        // A customer cannot approve their own payment, and the sandbox webhook is not routed.
        var confirm = call("POST", "/payments/sandbox/" + UUID.randomUUID() + "/confirm",
                Map.of("outcome", "SUCCEEDED"), customer, null);
        assertThat(confirm.statusCode()).withFailMessage(confirm.body()).isEqualTo(404);
        assertThat(call("POST", "/webhooks/payments/sandbox", Map.of("id", "evt_test"), null, null).statusCode())
                .isEqualTo(404);
        var checkout = call("POST", "/payments/checkout", Map.of("billIds", List.of(UUID.randomUUID()),
                "paymentMethod", "UPI"), customer, null, Map.of("Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(checkout.statusCode()).withFailMessage(checkout.body()).isEqualTo(503);
    }

    @Test
    void servesNoMetricsOnTheApiPort() throws Exception {
        var metrics = client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/prometheus"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(metrics.statusCode()).isEqualTo(404);
    }

    private HttpResponse<String> register(String email, String clientAddress) throws Exception {
        return call("POST", "/auth/register", registration(email, "9876512345"), null, null,
                Map.of("X-Forwarded-For", clientAddress));
    }
}
