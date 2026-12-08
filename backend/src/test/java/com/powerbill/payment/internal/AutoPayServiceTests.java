package com.powerbill.payment.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.powerbill.billing.BillingEvents;
import com.powerbill.billing.BillingLedger;
import com.powerbill.consumer.AccountDirectory;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.server.ResponseStatusException;

/**
 * Auto-pay mandates: which events and bills trigger a charge, the per-bill idempotency key, and every outcome that
 * leaves a bill for the next sweep. Checkout, the sandbox and the transaction manager are mocked.
 */
class AutoPayServiceTests {
    private final PaymentService payments = mock(PaymentService.class);
    private final SandboxGateway sandbox = mock(SandboxGateway.class);
    private final AccountDirectory accounts = mock(AccountDirectory.class);
    private final BillingLedger billing = mock(BillingLedger.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final UUID accountId = UUID.randomUUID();
    private final UUID userId = UUID.randomUUID();
    private final UUID billId = UUID.randomUUID();
    private final UUID paymentId = UUID.randomUUID();
    private final AutoPayService autoPay = service(true);

    // ----- Events -----

    @Test
    void anIssuedBillIsChargedOnlyWhenTheAccountHasAMandate() {
        when(accounts.autoPayEnabled(accountId)).thenReturn(false, true);
        mandateCharges(PaymentStatus.SUCCEEDED);

        autoPay.on(issued());
        verify(payments, never()).checkout(any(), any(), anyList(), any(), any(), any(), any(), any());

        autoPay.on(issued());
        verify(payments).checkout(any(), eq(userId), eq(List.of(billId)), eq(PaymentMethod.AUTO_PAY), any(), any(),
                any(), any());
    }

    @Test
    void onlyADebitNoteOnAMandateAccountTriggersACharge() {
        when(accounts.autoPayEnabled(accountId)).thenReturn(false, true);
        mandateCharges(PaymentStatus.SUCCEEDED);

        autoPay.on(adjusted("CREDIT"));
        verify(accounts, never()).autoPayEnabled(any());

        autoPay.on(adjusted("DEBIT"));
        verify(payments, never()).checkout(any(), any(), anyList(), any(), any(), any(), any(), any());

        autoPay.on(adjusted("DEBIT"));
        verify(payments).checkout(any(), any(), anyList(), any(), any(), any(), any(), any());
    }

    // ----- Settling one bill -----

    @Test
    void aSuccessfulChargeSettlesTheBillWithAKeyDerivedFromTheBillAndItsDebitNotes() {
        mandateCharges(PaymentStatus.SUCCEEDED);

        assertThat(autoPay.settle(accountId, billId)).isTrue();

        var key = ArgumentCaptor.forClass(UUID.class);
        verify(payments).checkout(any(), eq(userId), eq(List.of(billId)), eq(PaymentMethod.AUTO_PAY), key.capture(),
                any(), any(), any());
        assertThat(key.getValue()).isEqualTo(UUID.nameUUIDFromBytes(("gridiq:auto-pay:" + billId + ":150")
                .getBytes(StandardCharsets.UTF_8)));
        verify(sandbox).confirm(eq(accountId), eq(paymentId), eq(SandboxGateway.Outcome.SUCCEEDED), any());
        verify(transactions).commit(any());
    }

    @Test
    void aNewDebitNoteTotalGivesTheBillANewKey() {
        mandateCharges(PaymentStatus.SUCCEEDED);
        when(billing.header(billId)).thenReturn(Optional.of(header("ISSUED", "100", "150.00")),
                Optional.of(header("ISSUED", "100", "175.50")));

        autoPay.settle(accountId, billId);
        autoPay.settle(accountId, billId);

        var keys = ArgumentCaptor.forClass(UUID.class);
        verify(payments, times(2)).checkout(any(), any(), anyList(), any(), keys.capture(), any(), any(), any());
        assertThat(keys.getAllValues().get(0)).isNotEqualTo(keys.getAllValues().get(1));
        assertThat(keys.getAllValues().get(1)).isEqualTo(UUID.nameUUIDFromBytes(("gridiq:auto-pay:" + billId
                + ":175.5").getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void nothingIsChargedWithoutAPaymentGateway() {
        assertThat(service(false).settle(accountId, billId)).isFalse();
        verifyNoInteractions(accounts, billing, payments, sandbox);
    }

    @Test
    void aMissingOrInactiveAccountOrAMissingBillIsSkipped() {
        when(billing.header(billId)).thenReturn(Optional.of(header("ISSUED", "100", "0")));
        when(accounts.findAccount(accountId)).thenReturn(Optional.empty(), Optional.of(account("SUSPENDED")),
                Optional.of(account("ACTIVE")));

        assertThat(autoPay.settle(accountId, billId)).isFalse();
        assertThat(autoPay.settle(accountId, billId)).isFalse();
        when(billing.header(billId)).thenReturn(Optional.empty());
        assertThat(autoPay.settle(accountId, billId)).isFalse();
        verifyNoInteractions(payments, sandbox);
    }

    @Test
    void aReplayedCheckoutIsNotChargedAgain() {
        mandateCharges(PaymentStatus.SUCCEEDED);
        when(payments.checkout(any(), any(), anyList(), any(), any(), any(), any(), any()))
                .thenReturn(new PaymentService.Checkout(payment(PaymentStatus.INITIATED), true));

        assertThat(autoPay.settle(accountId, billId)).isFalse();
        verifyNoInteractions(sandbox);
    }

    @Test
    void aCheckoutThatIsNoLongerInitiatedIsNotChargedAgain() {
        mandateCharges(PaymentStatus.SUCCEEDED);
        when(payments.checkout(any(), any(), anyList(), any(), any(), any(), any(), any()))
                .thenReturn(new PaymentService.Checkout(payment(PaymentStatus.SUCCEEDED), false));

        assertThat(autoPay.settle(accountId, billId)).isFalse();
        verifyNoInteractions(sandbox);
    }

    @Test
    void aDeclinedChargeLeavesTheBillUnpaid() {
        mandateCharges(PaymentStatus.FAILED);

        assertThat(autoPay.settle(accountId, billId)).isFalse();
        verify(transactions).commit(any());
    }

    @Test
    void aCheckoutErrorRollsBackAndLeavesTheBillForTheSweep() {
        mandateCharges(PaymentStatus.SUCCEEDED);
        when(payments.checkout(any(), any(), anyList(), any(), any(), any(), any(), any()))
                .thenThrow(new ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT, "In progress"));

        assertThat(autoPay.settle(accountId, billId)).isFalse();
        verify(transactions).rollback(any());
        verify(transactions, never()).commit(any());
    }

    // ----- Daily sweep -----

    @Test
    void theSweepPaysOnlyOpenBillsWithSomethingOutstanding() {
        mandateCharges(PaymentStatus.SUCCEEDED);
        UUID other = UUID.randomUUID();
        when(accounts.autoPayAccounts()).thenReturn(List.of(accountId, other));
        var paid = header(UUID.randomUUID(), "PAID", "0", "0");
        var cleared = header(UUID.randomUUID(), "ISSUED", "0", "0");
        var disputed = header(UUID.randomUUID(), "DISPUTED", "500", "0");
        var overdue = header(UUID.randomUUID(), "OVERDUE", "320", "0");
        var partial = header(UUID.randomUUID(), "PARTIALLY_PAID", "80", "0");
        when(billing.recentBills(accountId, 24)).thenReturn(List.of(paid, cleared, disputed, overdue));
        when(billing.recentBills(other, 24)).thenReturn(List.of(partial));
        when(billing.header(any())).thenAnswer(call -> Optional.of(header(call.getArgument(0), "OVERDUE", "1", "0")));
        when(accounts.findAccount(other)).thenReturn(Optional.empty());

        assertThat(autoPay.run()).isEqualTo(1);

        verify(payments).checkout(any(), any(), eq(List.of(overdue.id())), any(), any(), any(), any(), any());
        verify(payments, times(1)).checkout(any(), any(), anyList(), any(), any(), any(), any(), any());
    }

    @Test
    void theScheduledSweepRunsWithOrWithoutBillsToPay() {
        mandateCharges(PaymentStatus.SUCCEEDED);
        when(accounts.autoPayAccounts()).thenReturn(List.of(), List.of(accountId));
        when(billing.recentBills(accountId, 24)).thenReturn(List.of(header("ISSUED", "100", "150.00")));

        autoPay.sweep();
        verifyNoInteractions(payments);

        autoPay.sweep();
        verify(payments).checkout(any(), any(), anyList(), any(), any(), any(), any(), any());
    }

    // ----- Helpers -----

    private void mandateCharges(PaymentStatus outcome) {
        when(accounts.findAccount(accountId)).thenReturn(Optional.of(account("ACTIVE")));
        when(billing.header(billId)).thenReturn(Optional.of(header("ISSUED", "100", "150.00")));
        when(payments.checkout(any(), any(), anyList(), any(), any(), any(), any(), any()))
                .thenReturn(new PaymentService.Checkout(payment(PaymentStatus.INITIATED), false));
        when(sandbox.confirm(eq(accountId), eq(paymentId), eq(SandboxGateway.Outcome.SUCCEEDED), any()))
                .thenReturn(payment(outcome));
    }

    private AutoPayService service(boolean canCharge) {
        return new AutoPayService(payments, sandbox, accounts, billing, new PaymentGateways(List.of(), canCharge),
                transactions);
    }

    private AccountDirectory.Account account(String status) {
        return new AccountDirectory.Account(accountId, userId, "PB-AUTO-01", "Vikram Shah", "RESIDENTIAL",
                "vikram@example.test", "9000000004", status, null);
    }

    private BillingLedger.BillHeader header(String status, String outstanding, String debitNotes) {
        return header(billId, status, outstanding, debitNotes);
    }

    private BillingLedger.BillHeader header(UUID id, String status, String outstanding, String debitNotes) {
        return new BillingLedger.BillHeader(id, "INV-AUTO", accountId, UUID.randomUUID(), YearMonth.of(2026, 5),
                new BigDecimal("300"), BigDecimal.ZERO, new BigDecimal("2400.00"), new BigDecimal(outstanding), status,
                LocalDate.of(2026, 6, 15), new BigDecimal(debitNotes));
    }

    private PaymentService.Payment payment(PaymentStatus status) {
        var created = OffsetDateTime.of(2026, 6, 20, 5, 0, 0, 0, ZoneOffset.UTC);
        return new PaymentService.Payment(paymentId, "PAY-AUTO0001", status, new BigDecimal("2400.00"), "INR",
                PaymentMethod.AUTO_PAY, "SANDBOX", "sbx_order_1", null, false, null, created, created.plusMinutes(30),
                null, List.of());
    }

    private BillingEvents.BillIssued issued() {
        return new BillingEvents.BillIssued(billId, "INV-AUTO", accountId, userId, "vikram@example.test", "2026-05",
                new BigDecimal("2400.00"), LocalDate.of(2026, 6, 15));
    }

    private BillingEvents.BillAdjusted adjusted(String type) {
        return new BillingEvents.BillAdjusted(billId, "INV-AUTO", accountId, "DN-1", type, new BigDecimal("150.00"));
    }
}
