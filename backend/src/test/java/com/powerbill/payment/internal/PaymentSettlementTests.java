package com.powerbill.payment.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.powerbill.audit.AuditAction;
import com.powerbill.billing.BillingLedger;
import com.powerbill.consumer.AccountDirectory;
import com.powerbill.payment.PaymentEvents;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Inbound gateway webhooks: signature and payload checks, duplicate and late events, amount mismatches, declines and
 * a ledger that refuses the settlement. The store, ledger and gateway are mocked.
 */
class PaymentSettlementTests {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final BigDecimal AMOUNT = new BigDecimal("1250.00");

    private final PaymentStore store = mock(PaymentStore.class);
    private final PaymentService payments = mock(PaymentService.class);
    private final BillingLedger billing = mock(BillingLedger.class);
    private final AccountDirectory accounts = mock(AccountDirectory.class);
    private final PaymentGateway gateway = mock(PaymentGateway.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final UUID id = UUID.randomUUID();
    private final UUID accountId = UUID.randomUUID();
    private final UUID customer = UUID.randomUUID();
    private final UUID initiator = UUID.randomUUID();
    private PaymentSettlement settlement;

    @BeforeEach
    void setUp() {
        when(gateway.webhookName()).thenReturn("sandbox");
        when(gateway.provider()).thenReturn("SANDBOX");
        when(gateway.verify(anyString(), anyString(), any())).thenReturn(true);
        settlement = new PaymentSettlement(store, payments, billing, accounts,
                new PaymentGateways(List.of(gateway), true), JSON, events, metrics);
        when(payments.view(any())).thenAnswer(call -> view(call.getArgument(0)));
    }

    // ----- Refused before the payment is read -----

    @Test
    void anUnknownProviderIs404() {
        assertStatus(() -> settlement.handle("stripe", body("payment.succeeded", AMOUNT), "sig"), HttpStatus.NOT_FOUND,
                "Unknown payment provider.");
    }

    @Test
    void theSandboxWebhookIsUnknownWhileTheSandboxIsOff() {
        var offline = new PaymentSettlement(store, payments, billing, accounts,
                new PaymentGateways(List.of(gateway), false), JSON, events, metrics);

        assertStatus(() -> offline.handle("sandbox", body("payment.succeeded", AMOUNT), "sig"), HttpStatus.NOT_FOUND,
                "Unknown payment provider.");
    }

    @Test
    void aBadSignatureIsRefused() {
        when(gateway.verify(anyString(), eq("forged"), any())).thenReturn(false);

        assertStatus(() -> settlement.handle("sandbox", body("payment.succeeded", AMOUNT), "forged"),
                HttpStatus.BAD_REQUEST, "The webhook signature is invalid.");
        verify(store, never()).find(any(), anyBoolean());
    }

    @Test
    void anOversizedBodyIsRefusedWithoutCheckingItsSignature() {
        assertStatus(() -> settlement.handle("sandbox", "x".repeat(20_001), "sig"), HttpStatus.BAD_REQUEST,
                "The webhook signature is invalid.");
        verify(gateway, never()).verify(anyString(), anyString(), any());
    }

    @Test
    void malformedJsonAndAMissingTransactionIdAreInvalidPayloads() {
        assertStatus(() -> settlement.handle("sandbox", "{not json", "sig"), HttpStatus.BAD_REQUEST,
                "The webhook payload is invalid.");
        assertStatus(() -> settlement.handle("sandbox", "{\"id\":\"evt_1\",\"type\":\"payment.succeeded\"}", "sig"),
                HttpStatus.BAD_REQUEST, "The webhook payload is invalid.");
    }

    @Test
    void anUnsafeEventIdOrAnUnknownEventTypeIsAnInvalidPayload() {
        assertStatus(() -> settlement.handle("sandbox", event("evt 1; drop", "payment.succeeded", data(AMOUNT)), "sig"),
                HttpStatus.BAD_REQUEST, "The webhook payload is invalid.");
        assertStatus(() -> settlement.handle("sandbox", event("evt_2", "payment.refunded", data(AMOUNT)), "sig"),
                HttpStatus.BAD_REQUEST, "The webhook payload is invalid.");
        verify(store, never()).find(any(), anyBoolean());
    }

    @Test
    void anEventForAnUnknownPaymentIs404() {
        assertStatus(() -> settlement.handle("sandbox", body("payment.succeeded", AMOUNT), "sig"),
                HttpStatus.NOT_FOUND, "Payment was not found.");
    }

    // ----- Duplicates and late events -----

    @Test
    void aDuplicateEventReturnsThePaymentWithoutSettlingAgain() {
        stubPayment(PaymentStatus.INITIATED);
        when(store.recordWebhook(anyString(), eq("sandbox"), eq(id), anyString())).thenReturn(false);

        var result = settlement.handle("sandbox", body("payment.succeeded", AMOUNT), "sig");

        assertThat(result.id()).isEqualTo(id);
        verify(billing, never()).settle(any(), any(), any(), anyList(), any());
        verify(store, never()).succeed(any(), any(), any());
    }

    @Test
    void anEventForAPaymentThatAlreadyFinishedChangesNothing() {
        stubPayment(PaymentStatus.EXPIRED);
        when(store.recordWebhook(anyString(), any(), any(), anyString())).thenReturn(true);

        var result = settlement.handle("sandbox", body("payment.succeeded", AMOUNT), "sig");

        assertThat(result.status()).isEqualTo(PaymentStatus.EXPIRED);
        verify(store, never()).fail(any(), any(), any(), anyBoolean());
        verify(billing, never()).settle(any(), any(), any(), anyList(), any());
    }

    @Test
    void aPendingPaymentCanStillSettle() {
        stubPayment(PaymentStatus.PENDING);
        when(store.recordWebhook(anyString(), any(), any(), anyString())).thenReturn(true);
        when(store.allocations(id)).thenReturn(List.of());

        settlement.handle("sandbox", body("payment.succeeded", AMOUNT), "sig");

        verify(store).succeed(eq(id), any(), any());
    }

    // ----- Bad amounts and timestamps -----

    @Test
    void aNonNumericAmountOrAnUnreadableTimestampIsAnInvalidPayload() {
        stubPayment(PaymentStatus.INITIATED);
        when(store.recordWebhook(anyString(), any(), any(), anyString())).thenReturn(true);
        var badAmount = data(AMOUNT);
        badAmount.put("amount", "twelve");
        var badTime = data(AMOUNT);
        badTime.put("occurredAt", "yesterday");

        assertStatus(() -> settlement.handle("sandbox", event("evt_a", "payment.succeeded", badAmount), "sig"),
                HttpStatus.BAD_REQUEST, "The webhook payload is invalid.");
        assertStatus(() -> settlement.handle("sandbox", event("evt_b", "payment.succeeded", badTime), "sig"),
                HttpStatus.BAD_REQUEST, "The webhook payload is invalid.");
    }

    @Test
    void anAmountThatDiffersFromTheCheckoutFailsThePayment() {
        stubPayment(PaymentStatus.INITIATED);
        when(store.recordWebhook(anyString(), any(), any(), anyString())).thenReturn(true);
        when(accounts.findAccount(accountId)).thenReturn(Optional.of(account()));

        settlement.handle("sandbox", body("payment.succeeded", new BigDecimal("1.00")), "sig");

        verify(store).fail(id, PaymentStatus.FAILED, "The gateway amount did not match the checkout amount.", true);
        var failed = only(PaymentEvents.PaymentFailed.class);
        assertThat(failed.userId()).isEqualTo(customer);
        verify(billing, never()).settle(any(), any(), any(), anyList(), any());
    }

    // ----- Declines -----

    @Test
    void aDeclineRecordsTheGatewayReasonAndNotifiesTheInitiatorWhenTheAccountIsGone() {
        stubPayment(PaymentStatus.INITIATED);
        when(store.recordWebhook(anyString(), any(), any(), anyString())).thenReturn(true);
        when(accounts.findAccount(accountId)).thenReturn(Optional.empty());
        var data = data(AMOUNT);
        data.put("failureReason", "Insufficient funds");

        settlement.handle("sandbox", event("evt_f", "payment.failed", data), "sig");

        verify(store).fail(id, PaymentStatus.FAILED, "Insufficient funds", true);
        var failed = only(PaymentEvents.PaymentFailed.class);
        assertThat(failed.userId()).isEqualTo(initiator);
        assertThat(failed.reason()).isEqualTo("Insufficient funds");
    }

    @Test
    void aDeclineWithoutAReasonSaysDeclinedAndALongReasonIsCutTo200Characters() {
        stubPayment(PaymentStatus.INITIATED);
        when(store.recordWebhook(anyString(), any(), any(), anyString())).thenReturn(true);
        var longReason = data(AMOUNT);
        longReason.put("failureReason", "r".repeat(250));

        settlement.handle("sandbox", event("evt_g", "payment.failed", data(AMOUNT)), "sig");
        settlement.handle("sandbox", event("evt_h", "payment.failed", longReason), "sig");

        verify(store).fail(id, PaymentStatus.FAILED, "Payment declined", true);
        verify(store).fail(id, PaymentStatus.FAILED, "r".repeat(200), true);
    }

    // ----- Success -----

    @Test
    void aSuccessSettlesTheBillsInIdOrderAndAnnouncesThePayment() {
        stubPayment(PaymentStatus.INITIATED);
        when(store.recordWebhook(anyString(), any(), any(), anyString())).thenReturn(true);
        when(accounts.findAccount(accountId)).thenReturn(Optional.of(account()));
        UUID low = UUID.fromString("10000000-0000-0000-0000-000000000001");
        UUID high = UUID.fromString("70000000-0000-0000-0000-000000000001");
        when(store.allocations(id)).thenReturn(List.of(
                new PaymentStore.Allocation(high, "INV-B", new BigDecimal("1000.00"), BigDecimal.ZERO),
                new PaymentStore.Allocation(low, "INV-A", new BigDecimal("200.00"), new BigDecimal("50.00"))));
        Instant occurred = Instant.now().minus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        var data = data(AMOUNT);
        data.put("occurredAt", occurred.toString());
        data.put("gatewayPaymentId", "sbx_pay_123");

        settlement.handle("sandbox", event("evt_ok", "payment.succeeded", data), "sig");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<BillingLedger.Allocation>> allocations = ArgumentCaptor.forClass(List.class);
        verify(billing).settle(eq(accountId), eq(id), eq("PAY-SETTLE0001"), allocations.capture(), eq(occurred));
        assertThat(allocations.getValue()).extracting(BillingLedger.Allocation::billId).containsExactly(low, high);
        assertThat(allocations.getValue().getFirst().lateFee()).isEqualByComparingTo("50.00");
        verify(store).succeed(id, "sbx_pay_123", occurred);
        var succeeded = only(PaymentEvents.PaymentSucceeded.class);
        assertThat(succeeded.userId()).isEqualTo(customer);
        assertThat(succeeded.method()).isEqualTo("UPI");
        assertThat(succeeded.billNumbers()).containsExactly("INV-B", "INV-A");
        assertThat(only(AuditAction.class).action()).isEqualTo("PAYMENT_SETTLED");
        assertThat(metrics.counter("powerbill.payments.settled").count()).isEqualTo(1.0);
        assertThat(metrics.counter("powerbill.payments.settled.amount").count()).isEqualTo(1250.0);
    }

    @Test
    void aTimestampInTheFutureSettlesAtTheTimeOfReceipt() {
        stubPayment(PaymentStatus.INITIATED);
        when(store.recordWebhook(anyString(), any(), any(), anyString())).thenReturn(true);
        when(store.allocations(id)).thenReturn(List.of());
        var data = data(AMOUNT);
        data.put("occurredAt", Instant.now().plus(1, ChronoUnit.DAYS).toString());
        Instant before = Instant.now();

        settlement.handle("sandbox", event("evt_future", "payment.succeeded", data), "sig");

        var settledAt = ArgumentCaptor.forClass(Instant.class);
        verify(store).succeed(eq(id), any(), settledAt.capture());
        assertThat(settledAt.getValue()).isBetween(before, Instant.now());
    }

    @Test
    void anEventWithoutATimestampSettlesNow() {
        stubPayment(PaymentStatus.INITIATED);
        when(store.recordWebhook(anyString(), any(), any(), anyString())).thenReturn(true);
        when(store.allocations(id)).thenReturn(List.of());
        var data = data(AMOUNT);
        data.remove("occurredAt");
        Instant before = Instant.now();

        settlement.handle("sandbox", event("evt_now", "payment.succeeded", data), "sig");

        var settledAt = ArgumentCaptor.forClass(Instant.class);
        verify(billing).settle(eq(accountId), eq(id), any(), anyList(), settledAt.capture());
        assertThat(settledAt.getValue()).isBetween(before, Instant.now());
    }

    @Test
    void aSettlementTheLedgerRefusesFailsThePaymentAndAsksForARefund() {
        stubPayment(PaymentStatus.INITIATED);
        when(store.recordWebhook(anyString(), any(), any(), anyString())).thenReturn(true);
        when(store.allocations(id)).thenReturn(List.of());
        doThrow(new BillingLedger.SettlementRejected("The bill was voided."))
                .when(billing).settle(any(), any(), any(), anyList(), any());

        settlement.handle("sandbox", body("payment.succeeded", AMOUNT), "sig");

        verify(store).fail(id, PaymentStatus.FAILED, "The bill was voided. The captured amount must be refunded.", true);
        verify(store, never()).succeed(any(), any(), any());
        assertThat(published(PaymentEvents.PaymentSucceeded.class)).isEmpty();
        assertThat(metrics.counter("powerbill.payments.settled").count()).isZero();
    }

    // ----- Helpers -----

    private void stubPayment(PaymentStatus status) {
        var transaction = new PaymentStore.Transaction(id, "PAY-SETTLE0001", UUID.randomUUID(), "hash", accountId,
                initiator, "SANDBOX", "sbx_order_1", null, PaymentMethod.UPI, AMOUNT, "INR", status, null, false,
                OffsetDateTime.now(ZoneOffset.UTC).plusMinutes(30), OffsetDateTime.now(ZoneOffset.UTC), null, 0);
        when(store.find(id, true)).thenReturn(Optional.of(transaction));
        when(store.find(id, false)).thenReturn(Optional.of(transaction));
    }

    private AccountDirectory.Account account() {
        return new AccountDirectory.Account(accountId, customer, "PB-PAY-01", "Kavya Rao", "RESIDENTIAL",
                "kavya@example.test", "9000000003", "ACTIVE", null);
    }

    private String body(String type, BigDecimal amount) {
        return event("evt_" + type.replace('.', '_'), type, data(amount));
    }

    private Map<String, Object> data(BigDecimal amount) {
        var data = new LinkedHashMap<String, Object>();
        data.put("transactionId", id.toString());
        data.put("amount", amount.toPlainString());
        data.put("occurredAt", Instant.now().minus(1, ChronoUnit.MINUTES).toString());
        return data;
    }

    private static String event(String eventId, String type, Map<String, Object> data) {
        var event = new LinkedHashMap<String, Object>();
        event.put("id", eventId);
        event.put("type", type);
        event.put("data", data);
        return JSON.writeValueAsString(event);
    }

    private static PaymentService.Payment view(PaymentStore.Transaction transaction) {
        return new PaymentService.Payment(transaction.id(), transaction.paymentReference(), transaction.status(),
                transaction.amount(), transaction.currency(), transaction.paymentMethod(),
                transaction.gatewayProvider(), transaction.gatewayOrderId(), transaction.gatewayPaymentId(),
                transaction.webhookVerified(), transaction.failureReason(), transaction.createdAt(),
                transaction.expiresAt(), transaction.completedAt(), List.of());
    }

    private <T> List<T> published(Class<T> type) {
        var captor = ArgumentCaptor.forClass(Object.class);
        verify(events, atLeast(0)).publishEvent(captor.capture());
        return captor.getAllValues().stream().filter(type::isInstance).map(type::cast).toList();
    }

    private <T> T only(Class<T> type) {
        var matches = published(type);
        assertThat(matches).hasSize(1);
        return matches.getFirst();
    }

    private static void assertStatus(ThrowingCallable call, HttpStatus status, String reason) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ResponseStatusException.class, error -> {
            assertThat(error.getStatusCode()).isEqualTo(status);
            assertThat(error.getReason()).isEqualTo(reason);
        });
    }
}
