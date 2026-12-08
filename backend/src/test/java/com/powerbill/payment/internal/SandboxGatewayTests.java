package com.powerbill.payment.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The built-in sandbox gateway: when it may confirm a payment, and the signed event it posts through the webhook
 * path for each outcome. The webhook handler is mocked and the signer is real, so each body's signature is checked.
 */
class SandboxGatewayTests {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final OffsetDateTime EXPIRES = OffsetDateTime.parse("2026-06-20T05:30:00Z");

    private final PaymentService payments = mock(PaymentService.class);
    private final PaymentSettlement settlement = mock(PaymentSettlement.class);
    private final WebhookSigner signer = new WebhookSigner("unit-test-webhook-signing-value-0123456789",
            new MockEnvironment());
    private final UUID accountId = UUID.randomUUID();
    private final UUID id = UUID.randomUUID();

    @Test
    void theSandboxAnswers404WhileItIsOff() {
        var gateway = gateway(false);

        assertStatus(() -> gateway.confirm(accountId, id, SandboxGateway.Outcome.SUCCEEDED, EXPIRES.toInstant()),
                HttpStatus.NOT_FOUND, "Not found.");
        verifyNoInteractions(payments, settlement);
    }

    @Test
    void aPaymentOfAnotherGatewayCannotBeConfirmedHere() {
        when(payments.owned(accountId, id)).thenReturn(transaction("RAZORPAY", PaymentStatus.INITIATED));

        assertStatus(() -> gateway(true).confirm(accountId, id, SandboxGateway.Outcome.SUCCEEDED,
                EXPIRES.minusMinutes(5).toInstant()), HttpStatus.CONFLICT,
                "This payment does not use the sandbox gateway.");
        verifyNoInteractions(settlement);
    }

    @Test
    void aPaymentThatAlreadyFinishedIsReturnedAsItIs() {
        var finished = transaction("SANDBOX", PaymentStatus.SUCCEEDED);
        var view = view(PaymentStatus.SUCCEEDED);
        when(payments.owned(accountId, id)).thenReturn(finished);
        when(payments.view(finished)).thenReturn(view);

        assertThat(gateway(true).confirm(accountId, id, SandboxGateway.Outcome.FAILED, EXPIRES.toInstant()))
                .isSameAs(view);
        verifyNoInteractions(settlement);
    }

    @Test
    void anExpiredCheckoutCannotBeConfirmed() {
        when(payments.owned(accountId, id)).thenReturn(transaction("SANDBOX", PaymentStatus.INITIATED));

        assertStatus(() -> gateway(true).confirm(accountId, id, SandboxGateway.Outcome.SUCCEEDED, EXPIRES.toInstant()),
                HttpStatus.CONFLICT, "This checkout has expired. Start a new payment.");
        assertStatus(() -> gateway(true).confirm(accountId, id, SandboxGateway.Outcome.SUCCEEDED,
                EXPIRES.plusSeconds(1).toInstant()), HttpStatus.CONFLICT, "This checkout has expired. Start a new payment.");
        verifyNoInteractions(settlement);
    }

    @Test
    void aSuccessIsPostedAsASignedSucceededEventForTheFullAmount() {
        Instant occurred = EXPIRES.minusMinutes(10).toInstant();
        when(payments.owned(accountId, id)).thenReturn(transaction("SANDBOX", PaymentStatus.INITIATED));
        var settled = view(PaymentStatus.SUCCEEDED);
        when(settlement.handle(eq("sandbox"), anyString(), anyString())).thenReturn(settled);

        assertThat(gateway(true).confirm(accountId, id, SandboxGateway.Outcome.SUCCEEDED, occurred)).isSameAs(settled);

        JsonNode event = posted();
        assertThat(event.path("id").asText()).matches("evt_[0-9a-f]{24}");
        assertThat(event.path("type").asText()).isEqualTo("payment.succeeded");
        assertThat(event.path("data").path("transactionId").asText()).isEqualTo(id.toString());
        assertThat(event.path("data").path("paymentReference").asText()).isEqualTo("PAY-SBX0001");
        assertThat(event.path("data").path("gatewayOrderId").asText()).isEqualTo("sbx_order_1");
        assertThat(event.path("data").path("gatewayPaymentId").asText()).matches("sbx_pay_[0-9A-F]{16}");
        assertThat(event.path("data").path("amount").asText()).isEqualTo("980.50");
        assertThat(event.path("data").path("occurredAt").asText()).isEqualTo(occurred.toString());
        assertThat(event.path("data").has("failureReason")).isFalse();
    }

    @Test
    void aFailureIsPostedAsASignedFailedEventWithTheIssuersReason() {
        when(payments.owned(accountId, id)).thenReturn(transaction("SANDBOX", PaymentStatus.INITIATED));
        when(settlement.handle(eq("sandbox"), anyString(), anyString())).thenReturn(view(PaymentStatus.FAILED));

        gateway(true).confirm(accountId, id, SandboxGateway.Outcome.FAILED, EXPIRES.minusMinutes(1).toInstant());

        JsonNode event = posted();
        assertThat(event.path("type").asText()).isEqualTo("payment.failed");
        assertThat(event.path("data").path("failureReason").asText()).isEqualTo("Declined by the sandbox issuer");
    }

    private JsonNode posted() {
        var body = ArgumentCaptor.forClass(String.class);
        var signature = ArgumentCaptor.forClass(String.class);
        verify(settlement).handle(eq("sandbox"), body.capture(), signature.capture());
        assertThat(signer.verify(body.getValue(), signature.getValue(), Instant.now())).isTrue();
        return JSON.readTree(body.getValue());
    }

    private SandboxGateway gateway(boolean sandboxEnabled) {
        return new SandboxGateway(payments, settlement, signer, JSON,
                new PaymentGateways(List.of(new SandboxPaymentGateway(signer)), sandboxEnabled));
    }

    private PaymentStore.Transaction transaction(String provider, PaymentStatus status) {
        return new PaymentStore.Transaction(id, "PAY-SBX0001", UUID.randomUUID(), "hash", accountId, UUID.randomUUID(),
                provider, "sbx_order_1", null, PaymentMethod.UPI, new BigDecimal("980.50"), "INR", status, null, false,
                EXPIRES, EXPIRES.minusMinutes(30), null, 0);
    }

    private PaymentService.Payment view(PaymentStatus status) {
        var created = OffsetDateTime.of(2026, 6, 20, 5, 0, 0, 0, ZoneOffset.UTC);
        return new PaymentService.Payment(id, "PAY-SBX0001", status, new BigDecimal("980.50"), "INR", PaymentMethod.UPI,
                "SANDBOX", "sbx_order_1", null, true, null, created, EXPIRES, created, List.of());
    }

    private static void assertStatus(ThrowingCallable call, HttpStatus status, String reason) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ResponseStatusException.class, error -> {
            assertThat(error.getStatusCode()).isEqualTo(status);
            assertThat(error.getReason()).isEqualTo(reason);
        });
    }
}
