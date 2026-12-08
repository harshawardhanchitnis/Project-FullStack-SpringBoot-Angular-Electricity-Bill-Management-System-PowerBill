package com.powerbill.billing.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import com.lowagie.text.pdf.PdfReader;
import com.lowagie.text.pdf.parser.PdfTextExtractor;
import com.powerbill.consumer.AccountDirectory;
import org.junit.jupiter.api.Test;

/** The invoice PDF: which energy rows, adjustment rows and surcharges appear for different kinds of bills. */
class InvoicePdfTests {
    private static final BigDecimal ZERO = BigDecimal.ZERO;
    private final InvoicePdf invoices = new InvoicePdf();

    @Test
    void aPlainBillShowsItsChargesAndNothingElse() throws IOException {
        var bill = bill("ISSUED", "0", "0", "0", "0");
        var lines = List.of(new BillingStore.Line(1, "ENERGY", "Energy charge", new BigDecimal("300.000"),
                new BigDecimal("6.50"), new BigDecimal("1950.00")),
                new BillingStore.Line(2, "FIXED", "Fixed charge", null, null, new BigDecimal("450.00")));

        String text = text(invoices.render(bill, point(false), lines, List.of(), ZERO));

        assertThat(text).contains("Tax invoice", "INV-PDF-0001", "Energy charge", "Fixed charge", "Invoice total",
                "Amount due", "Net billable");
        assertThat(text).doesNotContain("Exported (solar)", "Credit note", "Debit note", "Payments received",
                "accrued to date");
    }

    @Test
    void aSolarBillWithNotesPaymentsAndSurchargesShowsEveryRow() throws IOException {
        var bill = bill("PARTIALLY_PAID", "120.00", "50.00", "40.00", "1000.00");
        var notes = List.of(
                new BillingStore.Note(UUID.randomUUID(), "CN-0001", "CREDIT", new BigDecimal("50.00"), "Meter misread",
                        OffsetDateTime.parse("2026-06-05T05:00:00Z")),
                new BillingStore.Note(UUID.randomUUID(), "DN-0001", "DEBIT", new BigDecimal("120.00"), "Back billing",
                        OffsetDateTime.parse("2026-06-06T05:00:00Z")));

        String text = text(invoices.render(bill, point(true), List.of(), notes, new BigDecimal("12.34")));

        assertThat(text).contains("Exported (solar)", "Credit brought forward", "Credit carried forward",
                "Credit note CN-0001", "Debit note DN-0001", "Late payment surcharge", "Payments received",
                "Late payment surcharge accrued to date");
    }

    @Test
    void theDocumentIsAValidPdf() {
        byte[] pdf = invoices.render(bill("PAID", "0", "0", "0", "2400.00"), point(false), List.of(), List.of(), ZERO);

        assertThat(new String(pdf, 0, 5, java.nio.charset.StandardCharsets.ISO_8859_1)).isEqualTo("%PDF-");
    }

    private static String text(byte[] pdf) throws IOException {
        var reader = new PdfReader(pdf);
        try {
            var extractor = new PdfTextExtractor(reader);
            var text = new StringBuilder();
            for (int page = 1; page <= reader.getNumberOfPages(); page++) {
                text.append(extractor.getTextFromPage(page)).append('\n');
            }
            return text.toString().replaceAll("\\s+", " ");
        } finally {
            reader.close();
        }
    }

    private static BillingStore.BillRow bill(String status, String debits, String credits, String lateFee,
            String paid) {
        return new BillingStore.BillRow(UUID.randomUUID(), "INV-PDF-0001", UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), null, 2026, 5, LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 31), 744,
                new BigDecimal("420.000"), new BigDecimal("150.000"), new BigDecimal("40.000"), new BigDecimal("10.000"),
                new BigDecimal("300.000"), new BigDecimal("1950.00"), ZERO, new BigDecimal("450.00"), ZERO, ZERO,
                ZERO, new BigDecimal("2400.00"), new BigDecimal(lateFee), new BigDecimal(credits),
                new BigDecimal(debits), new BigDecimal(paid), LocalDate.of(2026, 6, 1), LocalDate.of(2026, 6, 15),
                status, null, null, 0, "RES-1", 2, "Residential", new BigDecimal("0.05"), new BigDecimal("10.00"), 3,
                null);
    }

    private static AccountDirectory.ServicePoint point(boolean solar) {
        var account = new AccountDirectory.Account(UUID.randomUUID(), UUID.randomUUID(), "PB-PDF-01", "Asha Menon",
                "RESIDENTIAL", "asha@example.test", "9000000005", "ACTIVE", null);
        return new AccountDirectory.ServicePoint(UUID.randomUUID(), "MTR-PDF-1", "DOMESTIC", new BigDecimal("5.00"),
                solar, solar ? new BigDecimal("3") : null, "ACTIVE", UUID.randomUUID(), "Home", "12 MG Road", "Pune",
                "Maharashtra", "411001", "West", null, account);
    }
}
