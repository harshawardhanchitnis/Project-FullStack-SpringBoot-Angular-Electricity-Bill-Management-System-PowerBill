package com.powerbill.billing.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

import org.junit.jupiter.api.Test;

/** Late fees accrue per part of a bill, each from its own due date (1% a day, capped at 10%, two grace days). */
class LateFeeTests {
    private static final LocalDate DUE = LocalDate.of(2026, 6, 15);

    @Test
    void chargesTheInvoiceFromItsDueDateAfterTheGracePeriod() {
        var bill = bill("1000.00", "0.00", "0.00", null);
        assertThat(BillingService.accruedLateFee(bill, DUE.plusDays(2))).isEqualByComparingTo("0.00");
        assertThat(BillingService.accruedLateFee(bill, DUE.plusDays(5))).isEqualByComparingTo("50.00");
        assertThat(BillingService.accruedLateFee(bill, DUE.plusDays(40))).isEqualByComparingTo("100.00");
    }

    @Test
    void chargesADebitNoteOnlyFromItsOwnDueDate() {
        // A 200.00 debit note issued 30 days after the bill was due falls due 15 days later.
        var bill = bill("1000.00", "200.00", "0.00", "200.00@" + DUE.plusDays(30));
        // Day 40: the invoice has hit its 10% cap; the note is not yet due, so it adds nothing.
        assertThat(BillingService.accruedLateFee(bill, DUE.plusDays(40))).isEqualByComparingTo("100.00");
        // Day 50: the note is 5 days past its own due date, so it adds 5% of 200.00.
        assertThat(BillingService.accruedLateFee(bill, DUE.plusDays(50))).isEqualByComparingTo("110.00");
    }

    @Test
    void appliesPaymentsToTheEarliestPartFirst() {
        // The invoice is paid in full; only the debit note is outstanding, and it is 3 days past its due date.
        var bill = bill("1000.00", "200.00", "1000.00", "200.00@" + DUE.plusDays(30));
        assertThat(BillingService.accruedLateFee(bill, DUE.plusDays(48))).isEqualByComparingTo("6.00");
        assertThat(bill.principalOutstanding()).isEqualByComparingTo("200.00");
    }

    @Test
    void neverDatesADebitNoteBeforeTheInvoice() {
        // A note issued 20 days before the bill was due would fall due 5 days early, so it takes the bill's due date.
        var bill = bill("1000.00", "100.00", "0.00", "100.00@" + DUE.minusDays(20));
        assertThat(BillingService.accruedLateFee(bill, DUE.plusDays(5))).isEqualByComparingTo("55.00");
    }

    private static BillingStore.BillRow bill(String total, String debits, String paid, String debitNotes) {
        BigDecimal zero = BigDecimal.ZERO;
        return new BillingStore.BillRow(UUID.randomUUID(), "INV-TEST", UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), null, 2026, 5, LocalDate.of(2026, 5, 1), LocalDate.of(2026, 6, 1), 744,
                new BigDecimal("300"), zero, zero, zero, new BigDecimal("300"), new BigDecimal(total), zero, zero, zero,
                zero, zero, new BigDecimal(total), zero, zero, new BigDecimal(debits), new BigDecimal(paid),
                LocalDate.of(2026, 6, 1), DUE, new BigDecimal(paid).signum() > 0 ? "PARTIALLY_PAID" : "OVERDUE", null,
                null, 0, "TEST", 1, "Test tariff", new BigDecimal("1.00"), new BigDecimal("10.00"), 2, debitNotes);
    }
}
