package com.powerbill.billing.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.powerbill.audit.AuditAction;
import com.powerbill.billing.BillingEvents;
import com.powerbill.billing.BillingLedger;
import com.powerbill.common.RequestContext;
import com.powerbill.consumer.AccountDirectory;
import com.powerbill.metering.MeterUsage;
import com.powerbill.tariff.TariffPricing;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/** Credit and debit notes, pricing what is due at checkout, and settling a payment against the ledger. */
@ExtendWith(MockitoExtension.class)
class BillingRulesTests {
    private static final LocalDate DUE = LocalDate.of(2026, 6, 15);
    private static final RequestContext REQUEST = new RequestContext("test", "127.0.0.1", "junit");
    private static final Instant SETTLED_AT = Instant.parse("2026-06-20T05:00:00Z");

    @Mock BillingStore store;
    @Mock AccountDirectory accounts;
    @Mock MeterUsage usage;
    @Mock TariffPricing pricing;
    @Mock ApplicationEventPublisher events;
    @Mock TransactionTemplate transactions;

    private final UUID accountId = UUID.randomUUID();
    private final UUID actor = UUID.randomUUID();
    private BillingService billing;

    @BeforeEach
    void setUp() {
        billing = new BillingService(store, accounts, usage, pricing, events, transactions, JsonMapper.builder().build(),
                new SimpleMeterRegistry());
    }

    // ----- Credit and debit notes -----

    @Test
    void refusesToAdjustAVoidBill() {
        var bill = bill("VOID", "1000.00", "0.00");
        when(store.bill(bill.id(), true)).thenReturn(Optional.of(bill));

        assertThatThrownBy(() -> billing.adjust(bill.id(), "CREDIT", new BigDecimal("10.00"), "Goodwill", actor,
                "BILLING_OFFICER", REQUEST)).isInstanceOfSatisfying(ResponseStatusException.class, error ->
                        assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        verify(store, never()).insertNote(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void answers404WhenTheBillToAdjustDoesNotExist() {
        UUID missing = UUID.randomUUID();
        when(store.bill(missing, true)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> billing.adjust(missing, "DEBIT", BigDecimal.ONE, "Correction", actor,
                "BILLING_OFFICER", REQUEST)).isInstanceOfSatisfying(ResponseStatusException.class, error ->
                        assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    @Test
    void refusesACreditNoteLargerThanTheOutstandingPrincipal() {
        var bill = bill("PARTIALLY_PAID", "1000.00", "400.00"); // 600.00 still owed
        when(store.bill(bill.id(), true)).thenReturn(Optional.of(bill));

        assertThatThrownBy(() -> billing.adjust(bill.id(), "CREDIT", new BigDecimal("600.01"), "Goodwill", actor,
                "BILLING_OFFICER", REQUEST)).isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                    assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(error.getReason()).contains("600.00");
                });
        verify(store, never()).insertNote(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void creditNoteForTheWholeOutstandingPrincipalReducesRevenueAndClearsTheBill() {
        var bill = bill("PARTIALLY_PAID", "1000.00", "400.00");
        when(store.bill(bill.id(), true)).thenReturn(Optional.of(bill));
        when(store.bill(bill.id(), false)).thenReturn(Optional.of(bill));

        billing.adjust(bill.id(), "CREDIT", new BigDecimal("600.00"), "  Meter reading goodwill  ", actor,
                "BILLING_OFFICER", REQUEST);

        var number = ArgumentCaptor.forClass(String.class);
        verify(store).insertNote(any(), number.capture(), eq(bill.id()), eq("CREDIT"), eq(new BigDecimal("600.00")),
                eq("Meter reading goodwill"), eq(actor));
        assertThat(number.getValue()).startsWith("CN-");
        verify(store).journal(any(), eq(accountId), eq("CREDIT_NOTE"), any(), any(), eq(List.of(
                new BillingStore.Entry("REVENUE_ADJUSTMENT", "DEBIT", new BigDecimal("600.00")),
                new BillingStore.Entry("RECEIVABLE", "CREDIT", new BigDecimal("600.00")))), any());
        verify(store).markPaidIfCleared(bill.id());
        verify(store, never()).markReopened(any());
        verify(events).publishEvent(new BillingEvents.BillAdjusted(bill.id(), bill.billNumber(), accountId,
                number.getValue(), "CREDIT", new BigDecimal("600.00")));
    }

    @Test
    void debitNoteReopensAPaidBill() {
        var bill = bill("PAID", "1000.00", "1000.00");
        when(store.bill(bill.id(), true)).thenReturn(Optional.of(bill));
        when(store.bill(bill.id(), false)).thenReturn(Optional.of(bill));

        billing.adjust(bill.id(), "DEBIT", new BigDecimal("50.00"), "Meter reading correction", actor,
                "BILLING_OFFICER", REQUEST);

        verify(store).journal(any(), eq(accountId), eq("DEBIT_NOTE"), any(), any(), eq(List.of(
                new BillingStore.Entry("RECEIVABLE", "DEBIT", new BigDecimal("50.00")),
                new BillingStore.Entry("REVENUE_ADJUSTMENT", "CREDIT", new BigDecimal("50.00")))), any());
        verify(store).markReopened(bill.id());
        var audit = ArgumentCaptor.forClass(Object.class);
        verify(events, org.mockito.Mockito.times(2)).publishEvent(audit.capture());
        assertThat(audit.getAllValues()).first().isInstanceOfSatisfying(AuditAction.class, action ->
                assertThat(action.action()).isEqualTo("DEBIT_NOTE_ISSUED"));
    }

    @Test
    void debitNoteLeavesAnOpenBillOpen() {
        var bill = bill("OVERDUE", "1000.00", "0.00");
        when(store.bill(bill.id(), true)).thenReturn(Optional.of(bill));
        when(store.bill(bill.id(), false)).thenReturn(Optional.of(bill));

        billing.adjust(bill.id(), "DEBIT", new BigDecimal("50.00"), "Meter reading correction", actor,
                "BILLING_OFFICER", REQUEST);

        verify(store, never()).markReopened(any());
        verify(store).markPaidIfCleared(bill.id());
    }

    // ----- Late fees -----

    @Test
    void aSettledBillAccruesNoLateFee() {
        assertThat(BillingService.accruedLateFee(bill("PAID", "1000.00", "1000.00"), DUE.plusDays(30)))
                .isEqualByComparingTo("0.00");
        assertThat(BillingService.accruedLateFee(bill("VOID", "1000.00", "0.00"), DUE.plusDays(30)))
                .isEqualByComparingTo("0.00");
    }

    @Test
    void aCreditLargerThanTheInvoiceReducesTheDebitNotesLikeAPayment() {
        // Invoice 1000.00 less a 1100.00 credit leaves -100.00, which clears 100.00 of the 300.00 debit note.
        var bill = row("OVERDUE", "1000.00", "1100.00", "300.00", "0.00", "300.00@" + DUE.plusDays(10));
        // The note falls due 25 days after the invoice; ten days past that, 200.00 at 1% a day is 20.00.
        assertThat(BillingService.accruedLateFee(bill, DUE.plusDays(35))).isEqualByComparingTo("20.00");
    }

    @Test
    void chargesNoLateFeeOnTheLastDayOfTheGracePeriod() {
        var bill = bill("OVERDUE", "1000.00", "0.00");
        assertThat(BillingService.accruedLateFee(bill, DUE.plusDays(2))).isEqualByComparingTo("0.00");
        assertThat(BillingService.accruedLateFee(bill, DUE.plusDays(3))).isEqualByComparingTo("30.00");
    }

    // ----- Pricing what is due at checkout -----

    @Test
    void refusesAnEmptyOrRepeatedOrOversizedSelectionOfBills() {
        UUID id = UUID.randomUUID();
        for (List<UUID> selection : List.of(List.<UUID>of(), List.of(id, id),
                java.util.stream.Stream.generate(UUID::randomUUID).limit(25).toList())) {
            assertThatThrownBy(() -> billing.lockPayables(accountId, selection, DUE))
                    .isInstanceOfSatisfying(ResponseStatusException.class, error ->
                            assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        }
        verify(store, never()).lockBills(any(), anyList());
    }

    @Test
    void answers404WhenASelectedBillBelongsToAnotherAccount() {
        var mine = bill("ISSUED", "1000.00", "0.00");
        UUID theirs = UUID.randomUUID();
        when(store.lockBills(eq(accountId), anyList())).thenReturn(List.of(mine));

        assertThatThrownBy(() -> billing.lockPayables(accountId, List.of(mine.id(), theirs), DUE))
                .isInstanceOfSatisfying(ResponseStatusException.class, error ->
                        assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    @Test
    void refusesABillWithNothingDue() {
        var paid = bill("PAID", "1000.00", "1000.00");
        var credited = row("ISSUED", "1000.00", "1000.00", "0.00", "0.00", null); // open, but fully credited
        for (var bill : List.of(paid, credited)) {
            when(store.lockBills(accountId, List.of(bill.id()))).thenReturn(List.of(bill));
            assertThatThrownBy(() -> billing.lockPayables(accountId, List.of(bill.id()), DUE))
                    .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                        assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(error.getReason()).contains("has nothing due");
                    });
        }
    }

    @Test
    void pricesEachBillWithItsLateFeeAndOrdersThemByDueDate() {
        var older = bill("OVERDUE", "1000.00", "0.00");
        var newer = withDueDate(bill("ISSUED", "500.00", "0.00"), DUE.plusMonths(1));
        when(store.lockBills(eq(accountId), anyList())).thenReturn(List.of(newer, older));

        var payables = billing.lockPayables(accountId, List.of(newer.id(), older.id()), DUE.plusDays(5));

        assertThat(payables).extracting(BillingLedger.Payable::billId).containsExactly(older.id(), newer.id());
        assertThat(payables.get(0).principalDue()).isEqualByComparingTo("1000.00");
        assertThat(payables.get(0).lateFeeDue()).isEqualByComparingTo("50.00");
        assertThat(payables.get(0).totalDue()).isEqualByComparingTo("1050.00");
        assertThat(payables.get(1).lateFeeDue()).isEqualByComparingTo("0.00");
    }

    // ----- Settling a payment -----

    @Test
    void rejectsASettlementWhenABillNoLongerBelongsToTheAccount() {
        var allocation = new BillingLedger.Allocation(UUID.randomUUID(), new BigDecimal("1000.00"), BigDecimal.ZERO);
        when(store.lockBills(accountId, List.of(allocation.billId()))).thenReturn(List.of());

        assertThatThrownBy(() -> billing.settle(accountId, UUID.randomUUID(), "PAY-1", List.of(allocation), SETTLED_AT))
                .isInstanceOf(BillingLedger.SettlementRejected.class);
        verify(store, never()).markSettled(any(), any(), any(), any());
    }

    @Test
    void rejectsTheWholeSettlementWhenAnyBillChangedAfterCheckout() {
        var unchanged = bill("ISSUED", "1000.00", "0.00");
        var changed = bill("ISSUED", "500.00", "0.00");
        var allocations = List.of(
                new BillingLedger.Allocation(unchanged.id(), new BigDecimal("1000.00"), BigDecimal.ZERO),
                new BillingLedger.Allocation(changed.id(), new BigDecimal("520.00"), BigDecimal.ZERO));
        when(store.lockBills(eq(accountId), anyList())).thenReturn(List.of(unchanged, changed));

        assertThatThrownBy(() -> billing.settle(accountId, UUID.randomUUID(), "PAY-1", allocations, SETTLED_AT))
                .isInstanceOf(BillingLedger.SettlementRejected.class).hasMessageContaining(changed.billNumber());
        verify(store, never()).markSettled(any(), any(), any(), any());
        verify(store, never()).journal(any(), any(), any(), any(), any(), anyList(), any());
    }

    @Test
    void rejectsALateFeeAboveTheTariffCap() {
        var bill = bill("OVERDUE", "1000.00", "0.00"); // the cap is 10%, so at most 100.00
        var allocation = new BillingLedger.Allocation(bill.id(), new BigDecimal("1000.00"), new BigDecimal("100.01"));
        when(store.lockBills(accountId, List.of(bill.id()))).thenReturn(List.of(bill));

        assertThatThrownBy(() -> billing.settle(accountId, UUID.randomUUID(), "PAY-1", List.of(allocation), SETTLED_AT))
                .isInstanceOf(BillingLedger.SettlementRejected.class);
    }

    @Test
    void settlesEachBillAndJournalsTheLateFeeAndThePaymentTotal() {
        var overdue = bill("OVERDUE", "1000.00", "0.00");
        var issued = bill("ISSUED", "500.00", "0.00");
        UUID paymentId = UUID.randomUUID();
        var allocations = List.of(
                new BillingLedger.Allocation(overdue.id(), new BigDecimal("1000.00"), new BigDecimal("50.00")),
                new BillingLedger.Allocation(issued.id(), new BigDecimal("500.00"), BigDecimal.ZERO));
        when(store.lockBills(eq(accountId), anyList())).thenReturn(List.of(overdue, issued));
        var account = new AccountDirectory.Account(accountId, UUID.randomUUID(), "PB-1", "Ananya", "RESIDENTIAL",
                "ananya@example.test", "9000000001", "ACTIVE", null);
        when(accounts.findAccount(accountId)).thenReturn(Optional.of(account));

        billing.settle(accountId, paymentId, "PAY-1", allocations, SETTLED_AT);

        verify(store).journal(any(), eq(accountId), eq("LATE_FEE"), eq(overdue.id()), any(), eq(List.of(
                new BillingStore.Entry("RECEIVABLE", "DEBIT", new BigDecimal("50.00")),
                new BillingStore.Entry("LATE_FEE_INCOME", "CREDIT", new BigDecimal("50.00")))), eq(SETTLED_AT));
        verify(store, never()).journal(any(), any(), eq("LATE_FEE"), eq(issued.id()), any(), anyList(), any());
        verify(store).journal(any(), eq(accountId), eq("PAYMENT"), eq(paymentId), eq("Payment PAY-1"), eq(List.of(
                new BillingStore.Entry("GATEWAY_CLEARING", "DEBIT", new BigDecimal("1550.00")),
                new BillingStore.Entry("RECEIVABLE", "CREDIT", new BigDecimal("1550.00")))), eq(SETTLED_AT));
        verify(store).markSettled(overdue.id(), new BigDecimal("1000.00"), new BigDecimal("50.00"), SETTLED_AT);
        verify(store).markSettled(issued.id(), new BigDecimal("500.00"), BigDecimal.ZERO, SETTLED_AT);
        verify(events).publishEvent(new BillingEvents.BillSettled(overdue.id(), overdue.billNumber(), accountId,
                account.userId(), new BigDecimal("1050.00")));
    }

    /** A bill with no notes and no late fee paid, due on {@link #DUE}, at 1% a day capped at 10% after two days. */
    private BillingStore.BillRow bill(String status, String total, String paid) {
        return row(status, total, "0.00", "0.00", paid, null);
    }

    private BillingStore.BillRow row(String status, String total, String credits, String debits, String paid,
            String debitNotes) {
        BigDecimal zero = BigDecimal.ZERO;
        return new BillingStore.BillRow(UUID.randomUUID(), "INV-" + UUID.randomUUID().toString().substring(0, 8),
                accountId, UUID.randomUUID(), UUID.randomUUID(), null, 2026, 5, LocalDate.of(2026, 5, 1),
                LocalDate.of(2026, 6, 1), 744, new BigDecimal("300"), zero, zero, zero, new BigDecimal("300"),
                new BigDecimal(total), zero, zero, zero, zero, zero, new BigDecimal(total), zero,
                new BigDecimal(credits), new BigDecimal(debits), new BigDecimal(paid), LocalDate.of(2026, 6, 1), DUE,
                status, null, null, 0, "TEST", 1, "Test tariff", new BigDecimal("1.00"), new BigDecimal("10.00"), 2,
                debitNotes);
    }

    private static BillingStore.BillRow withDueDate(BillingStore.BillRow bill, LocalDate due) {
        return new BillingStore.BillRow(bill.id(), bill.billNumber(), bill.consumerAccountId(), bill.meterId(),
                bill.tariffPlanId(), bill.billingRunId(), bill.billingYear(), bill.billingMonth(), bill.periodStart(),
                bill.periodEnd(), bill.intervalCount(), bill.importKwh(), bill.exportKwh(), bill.openingCreditKwh(),
                bill.carriedForwardCreditKwh(), bill.netBillableKwh(), bill.energyCharge(), bill.todAdjustment(),
                bill.fixedCharge(), bill.facCharge(), bill.solarExportCredit(), bill.taxAmount(), bill.totalAmount(),
                bill.lateFee(), bill.creditNoteTotal(), bill.debitNoteTotal(), bill.paidAmount(), bill.issueDate(), due,
                bill.status(), bill.issuedAt(), bill.paidAt(), bill.version(), bill.tariffCode(), bill.tariffVersion(),
                bill.tariffName(), bill.lateFeeDailyPct(), bill.lateFeeCapPct(), bill.graceDays(), bill.debitNotes());
    }
}
