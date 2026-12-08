package com.powerbill.payment.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import com.powerbill.audit.AuditAction;
import com.powerbill.billing.BillingLedger;
import com.powerbill.common.RequestContext;
import com.powerbill.consumer.AccountDirectory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** The decisions checkout makes before it creates a payment: replays, key reuse, nothing due and open checkouts. */
@ExtendWith(MockitoExtension.class)
class PaymentCheckoutTests {
    private static final LocalDate TODAY = LocalDate.of(2026, 6, 20);
    private static final Instant NOW = Instant.parse("2026-06-20T05:00:00Z");
    private static final RequestContext REQUEST = new RequestContext("test", "127.0.0.1", "junit");

    @Mock PaymentStore store;
    @Mock BillingLedger billing;
    @Mock AccountDirectory accounts;
    @Mock PaymentGateway gateway;
    @Mock ApplicationEventPublisher events;

    private final AccountDirectory.Account account = account("ACTIVE");
    private final UUID key = UUID.randomUUID();
    private final UUID first = UUID.randomUUID();
    private final UUID second = UUID.randomUUID();
    private PaymentService payments;

    @BeforeEach
    void setUp() {
        payments = new PaymentService(store, billing, accounts, new PaymentGateways(List.of(gateway), true), events);
        lenient().when(gateway.provider()).thenReturn("SANDBOX");
        lenient().when(gateway.createOrder(any(), any(), eq("INR"))).thenReturn("sbx_order_test");
    }

    @Test
    void createsAnInitiatedPaymentWithOneAllocationPerBillForTheTotalDue() {
        var payment = newCheckout(List.of(first, second), PaymentMethod.UPI);

        assertThat(payment.status()).isEqualTo(PaymentStatus.INITIATED);
        assertThat(payment.paymentMethod()).isEqualTo(PaymentMethod.UPI);
        assertThat(payment.amount()).isEqualByComparingTo("1580.00"); // 1000 + 50 late fee + 500 + 30 late fee
        assertThat(payment.gatewayProvider()).isEqualTo("SANDBOX");
        assertThat(payment.expiresAt().toInstant()).isEqualTo(NOW.plus(PaymentService.CHECKOUT_TTL));
        verify(store).allocate(payment.id(), first, new BigDecimal("1000.00"), new BigDecimal("50.00"));
        verify(store).allocate(payment.id(), second, new BigDecimal("500.00"), new BigDecimal("30.00"));
        var audit = ArgumentCaptor.forClass(AuditAction.class);
        verify(events).publishEvent(audit.capture());
        assertThat(audit.getValue().action()).isEqualTo("PAYMENT_INITIATED");
    }

    @Test
    void replaysTheEarlierPaymentForTheSameKeyAndBillsWithoutLockingThemAgain() {
        var earlier = newCheckout(List.of(first, second), PaymentMethod.UPI);
        when(store.byKey(account.id(), key)).thenReturn(Optional.of(earlier));

        // The same bills in another order are the same request.
        var replay = payments.checkout(account, account.userId(), List.of(second, first), PaymentMethod.UPI, key,
                TODAY, NOW, REQUEST);

        assertThat(replay.replayed()).isTrue();
        assertThat(replay.payment().id()).isEqualTo(earlier.id());
        verify(billing, times(1)).lockPayables(any(), anyList(), any());
        verify(store, times(1)).insert(any());
    }

    @Test
    void refusesAKeyReusedForADifferentPaymentMethodWith422() {
        var earlier = newCheckout(List.of(first), PaymentMethod.UPI);
        when(store.byKey(account.id(), key)).thenReturn(Optional.of(earlier));

        assertThatThrownBy(() -> payments.checkout(account, account.userId(), List.of(first),
                PaymentMethod.NET_BANKING, key, TODAY, NOW, REQUEST))
                .isInstanceOfSatisfying(ResponseStatusException.class, error ->
                        assertThat(error.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT));
        verify(store, times(1)).insert(any());
    }

    @Test
    void refusesAKeyReusedForDifferentBillsWith422() {
        var earlier = newCheckout(List.of(first), PaymentMethod.UPI);
        when(store.byKey(account.id(), key)).thenReturn(Optional.of(earlier));

        assertThatThrownBy(() -> payments.checkout(account, account.userId(), List.of(first, second),
                PaymentMethod.UPI, key, TODAY, NOW, REQUEST))
                .isInstanceOfSatisfying(ResponseStatusException.class, error ->
                        assertThat(error.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT));
    }

    @Test
    void replaysAPaymentThatAConcurrentRequestCreatedWhileTheBillsWereLocked() {
        var concurrent = newCheckout(List.of(first), PaymentMethod.UPI);
        // The key is free on the first look and taken once this request holds the bill locks.
        when(store.byKey(account.id(), key)).thenReturn(Optional.empty(), Optional.of(concurrent));

        var result = payments.checkout(account, account.userId(), List.of(first), PaymentMethod.UPI, key, TODAY, NOW,
                REQUEST);

        assertThat(result.replayed()).isTrue();
        assertThat(result.payment().id()).isEqualTo(concurrent.id());
        verify(store, times(1)).insert(any());
        verify(store, times(1)).billHasOpenPayment(anyList(), any());
    }

    @Test
    void refusesBillsWithNothingDueAndCreatesNoPayment() {
        when(store.byKey(account.id(), key)).thenReturn(Optional.empty());
        when(billing.lockPayables(account.id(), List.of(first), TODAY))
                .thenThrow(new ResponseStatusException(HttpStatus.CONFLICT, "Bill INV-1 has nothing due."));

        assertThatThrownBy(() -> payments.checkout(account, account.userId(), List.of(first), PaymentMethod.UPI, key,
                TODAY, NOW, REQUEST))
                .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                    assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(error.getReason()).contains("nothing due");
                });
        verify(store, never()).insert(any());
        verify(store, never()).allocate(any(), any(), any(), any());
        verifyNoInteractions(events);
    }

    @Test
    void refusesBillsThatAnotherOpenCheckoutHoldsAndCreatesNoPayment() {
        when(store.byKey(account.id(), key)).thenReturn(Optional.empty());
        when(billing.lockPayables(account.id(), List.of(first), TODAY)).thenReturn(List.of(payable(first, "1000.00",
                "0.00")));
        when(store.billHasOpenPayment(List.of(first), NOW)).thenReturn(true);

        assertThatThrownBy(() -> payments.checkout(account, account.userId(), List.of(first), PaymentMethod.UPI, key,
                TODAY, NOW, REQUEST))
                .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                    assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(error.getReason()).contains("already in progress");
                });
        verify(store, never()).insert(any());
        verifyNoInteractions(events);
    }

    @Test
    void refusesAnInactiveAccountBeforeLookingAtItsBills() {
        var suspended = account("SUSPENDED");

        assertThatThrownBy(() -> payments.checkout(suspended, suspended.userId(), List.of(first), PaymentMethod.UPI,
                key, TODAY, NOW, REQUEST))
                .isInstanceOfSatisfying(ResponseStatusException.class, error ->
                        assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        verifyNoInteractions(billing, store);
    }

    @Test
    void answers503BeforeLockingBillsWhenNoGatewayIsConfigured() {
        var offline = new PaymentService(store, billing, accounts, new PaymentGateways(List.of(gateway), false), events);

        assertThatThrownBy(() -> offline.checkout(account, account.userId(), List.of(first), PaymentMethod.UPI, key,
                TODAY, NOW, REQUEST))
                .isInstanceOfSatisfying(ResponseStatusException.class, error ->
                        assertThat(error.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
        verifyNoInteractions(billing, store);
    }

    @Test
    void requiresAPaymentMethod() {
        assertThatThrownBy(() -> payments.checkout(account, account.userId(), List.of(first), null, key, TODAY, NOW,
                REQUEST))
                .isInstanceOfSatisfying(ResponseStatusException.class, error ->
                        assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        verifyNoInteractions(billing, store);
    }

    /** Runs a successful first checkout for these bills and returns the payment row it inserted. */
    private PaymentStore.Transaction newCheckout(List<UUID> bills, PaymentMethod method) {
        when(store.byKey(account.id(), key)).thenReturn(Optional.empty());
        var payables = bills.stream().map(id -> id.equals(first) ? payable(id, "1000.00", "50.00")
                : payable(id, "500.00", "30.00")).toList();
        when(billing.lockPayables(account.id(), bills, TODAY)).thenReturn(payables);
        when(store.billHasOpenPayment(bills, NOW)).thenReturn(false);
        var inserted = new AtomicReference<PaymentStore.Transaction>();
        doAnswer(call -> {
            inserted.set(call.getArgument(0));
            return null;
        }).when(store).insert(any());
        when(store.find(any(), eq(false))).thenAnswer(call -> Optional.ofNullable(inserted.get()));

        var result = payments.checkout(account, account.userId(), bills, method, key, TODAY, NOW, REQUEST);

        assertThat(result.replayed()).isFalse();
        assertThat(result.payment().id()).isEqualTo(inserted.get().id());
        return inserted.get();
    }

    private static BillingLedger.Payable payable(UUID billId, String principal, String lateFee) {
        return new BillingLedger.Payable(billId, "INV-" + billId.toString().substring(0, 6), "OVERDUE",
                new BigDecimal(principal), new BigDecimal(lateFee), TODAY.minusDays(10));
    }

    private static AccountDirectory.Account account(String status) {
        return new AccountDirectory.Account(UUID.randomUUID(), UUID.randomUUID(), "PB-TEST-01", "Ananya Kulkarni",
                "RESIDENTIAL", "ananya@example.test", "9000000001", status, null);
    }
}
