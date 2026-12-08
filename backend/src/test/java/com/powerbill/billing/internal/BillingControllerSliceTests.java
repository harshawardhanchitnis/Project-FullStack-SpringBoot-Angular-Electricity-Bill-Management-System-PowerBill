package com.powerbill.billing.internal;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.notNullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.powerbill.billing.BillingLedger;
import com.powerbill.common.WebSliceSupport;
import com.powerbill.consumer.AccountDirectory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Bill detail, PDF, ledger, generation, billing runs and adjustments at the controller boundary: validation, the
 * Idempotency-Key check, ownership, role rules and RFC 7807 problem bodies. The bill lists are covered elsewhere.
 */
@WebMvcTest(BillingController.class)
@Import(WebSliceSupport.class)
class BillingControllerSliceTests {
    private static final UUID USER = UUID.randomUUID();
    private static final UUID STAFF = UUID.randomUUID();
    private static final AccountDirectory.Account ACCOUNT = new AccountDirectory.Account(UUID.randomUUID(), USER,
            "PB-TEST-03", "Nikhil Joshi", "RESIDENTIAL", "nikhil@example.test", "9000000006", "ACTIVE", null);
    private static final UUID METER = UUID.randomUUID();

    @Autowired MockMvc mvc;
    @MockitoBean BillingService billing;
    @MockitoBean BillingStore store;
    @MockitoBean AccountDirectory accounts;
    @MockitoBean InvoicePdf invoices;
    @MockitoBean BillCursors cursors;

    // ----- Customer -----

    @Test
    void theOwnerSeesTheBillWithItsMeterConsumerAndLines() throws Exception {
        var bill = bill(ACCOUNT.id(), "PAID");
        when(accounts.accountForUser(USER)).thenReturn(Optional.of(ACCOUNT));
        when(store.bill(bill.id(), false)).thenReturn(Optional.of(bill));
        when(accounts.servicePoint(METER)).thenReturn(point());
        when(store.lines(bill.id())).thenReturn(List.of(new BillingStore.Line(1, "ENERGY", "Energy charge",
                new BigDecimal("300"), new BigDecimal("6.50"), new BigDecimal("1950.00"))));

        mvc.perform(get("/api/v1/bills/" + bill.id()).with(customer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bill.billNumber").value("INV-SLICE-01"))
                .andExpect(jsonPath("$.bill.meterSerial").value("MTR-SLICE-1"))
                .andExpect(jsonPath("$.bill.accruedLateFee").value(0.0))
                .andExpect(jsonPath("$.consumerNumber").value("PB-TEST-03"))
                .andExpect(jsonPath("$.premiseLabel").value("Home"))
                .andExpect(jsonPath("$.lineItems[0].description").value("Energy charge"));
    }

    @Test
    void anotherAccountsBillIsReportedAsMissing() throws Exception {
        var bill = bill(UUID.randomUUID(), "ISSUED");
        when(accounts.accountForUser(USER)).thenReturn(Optional.of(ACCOUNT));
        when(store.bill(bill.id(), false)).thenReturn(Optional.of(bill));

        mvc.perform(get("/api/v1/bills/" + bill.id()).with(customer()).header("X-Request-Id", "slice-test"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Bill was not found."))
                .andExpect(jsonPath("$.correlationId").value("slice-test"));
        verifyNoInteractions(invoices);
    }

    @Test
    void aUserWithoutAConsumerAccountGets404() throws Exception {
        when(accounts.accountForUser(USER)).thenReturn(Optional.empty());

        mvc.perform(get("/api/v1/bills/summary").with(customer()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("Consumer account was not found."));
    }

    @Test
    void theOwnerDownloadsTheInvoiceAsAnUncachedPdfAttachment() throws Exception {
        var bill = bill(ACCOUNT.id(), "ISSUED");
        when(accounts.accountForUser(USER)).thenReturn(Optional.of(ACCOUNT));
        when(store.bill(bill.id(), false)).thenReturn(Optional.of(bill));
        when(accounts.servicePoint(METER)).thenReturn(point());
        when(invoices.render(eq(bill), any(), any(), any(), any())).thenReturn("%PDF-1.4 test".getBytes());

        mvc.perform(get("/api/v1/bills/" + bill.id() + "/pdf").with(customer()))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_PDF))
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(header().string("Content-Disposition", containsString("INV-SLICE-01.pdf")));
        verify(invoices).render(eq(bill), any(), any(), any(), eq(new BigDecimal("0.00")));
    }

    @Test
    void theSummaryReportsTheAccountsReceivables() throws Exception {
        when(accounts.accountForUser(USER)).thenReturn(Optional.of(ACCOUNT));
        when(billing.receivables(ACCOUNT.id())).thenReturn(new BillingLedger.Receivables(2, 1,
                new BigDecimal("3100.00"), new BigDecimal("40.00"), LocalDate.of(2026, 6, 15)));

        mvc.perform(get("/api/v1/bills/summary").with(customer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.openBills").value(2))
                .andExpect(jsonPath("$.overdueBills").value(1));
    }

    @Test
    void theCustomerLedgerLimitIsKeptBetweenOneAnd200() throws Exception {
        when(accounts.accountForUser(USER)).thenReturn(Optional.of(ACCOUNT));

        mvc.perform(get("/api/v1/consumers/me/ledger").param("limit", "500").with(customer()))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/consumers/me/ledger").param("limit", "0").with(customer()))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/consumers/me/ledger").with(customer())).andExpect(status().isOk());

        verify(store).ledger(ACCOUNT.id(), 200);
        verify(store).ledger(ACCOUNT.id(), 1);
        verify(store).ledger(ACCOUNT.id(), 50);
    }

    // ----- Operations -----

    @Test
    void supportAgentsCanReadABillAndItsPdf() throws Exception {
        var bill = bill(ACCOUNT.id(), "PAID");
        when(store.bill(bill.id(), false)).thenReturn(Optional.of(bill));
        when(accounts.servicePoint(METER)).thenReturn(point());
        when(invoices.render(any(), any(), any(), any(), any())).thenReturn(new byte[] {'%', 'P', 'D', 'F'});

        mvc.perform(get("/api/v1/ops/bills/" + bill.id()).with(staff("SUPPORT_AGENT")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.consumerName").value("Nikhil Joshi"));
        mvc.perform(get("/api/v1/ops/bills/" + bill.id() + "/pdf").with(staff("SUPPORT_AGENT")))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_PDF));
    }

    @Test
    void anUnknownBillIs404ForStaff() throws Exception {
        UUID id = UUID.randomUUID();
        when(store.bill(id, false)).thenReturn(Optional.empty());

        mvc.perform(get("/api/v1/ops/bills/" + id).with(staff("BILLING_OFFICER")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("Bill was not found."));
        mvc.perform(get("/api/v1/ops/bills/" + id + "/pdf").with(staff("BILLING_OFFICER")))
                .andExpect(status().isNotFound());
    }

    @Test
    void generatingABillValidatesTheMeterYearAndMonth() throws Exception {
        mvc.perform(post("/api/v1/ops/bills/generate").with(staff("BILLING_OFFICER"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"year\":1999,\"month\":13}")
                        .header("X-Request-Id", "slice-test"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("One or more fields are invalid."))
                .andExpect(jsonPath("$.fieldErrors.meterId").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.year").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.month").value(notNullValue()))
                .andExpect(jsonPath("$.correlationId").value("slice-test"));
        verifyNoInteractions(billing);
    }

    @Test
    void generatingABillPassesTheMonthCallerAndRoleAndAnswers201() throws Exception {
        var bill = bill(ACCOUNT.id(), "ISSUED");
        when(billing.generateOne(eq(METER), eq(YearMonth.of(2026, 5)), eq(STAFF), eq("BILLING_OFFICER"), any()))
                .thenReturn(bill);
        when(accounts.servicePoint(METER)).thenReturn(point());

        mvc.perform(post("/api/v1/ops/bills/generate").with(staff("BILLING_OFFICER"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"meterId\":\"" + METER + "\",\"year\":2026,\"month\":5}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.bill.period").value("2026-05"));
    }

    @Test
    void aBillingRunRefusesAnIdempotencyKeyThatIsNotAUuid() throws Exception {
        mvc.perform(post("/api/v1/ops/bills/runs").with(staff("SUPER_ADMIN")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"year\":2026,\"month\":5,\"dryRun\":true}").header("Idempotency-Key", "run-may"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("The Idempotency-Key must be a UUID."));
        verifyNoInteractions(billing);
    }

    @Test
    void aBillingRunPassesTheKeyWhenOneIsSentAndNullOtherwise() throws Exception {
        UUID key = UUID.randomUUID();
        var result = new BillingService.RunResult(null, List.of(), List.of(), BigDecimal.ZERO);
        when(billing.run(eq(YearMonth.of(2026, 5)), eq(true), eq(null), eq(STAFF), eq("SUPER_ADMIN"), any()))
                .thenReturn(result);
        when(billing.run(eq(YearMonth.of(2026, 5)), eq(false), eq(key), eq(STAFF), eq("SUPER_ADMIN"), any()))
                .thenReturn(result);

        mvc.perform(post("/api/v1/ops/bills/runs").with(staff("SUPER_ADMIN")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"year\":2026,\"month\":5,\"dryRun\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalBilledInr").value(0));
        mvc.perform(post("/api/v1/ops/bills/runs").with(staff("SUPER_ADMIN")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"year\":2026,\"month\":5,\"dryRun\":false}").header("Idempotency-Key", key.toString()))
                .andExpect(status().isOk());

        verify(billing).run(eq(YearMonth.of(2026, 5)), eq(true), eq(null), eq(STAFF), eq("SUPER_ADMIN"), any());
        verify(billing).run(eq(YearMonth.of(2026, 5)), eq(false), eq(key), eq(STAFF), eq("SUPER_ADMIN"), any());
    }

    @Test
    void aBillingRunValidatesTheMonth() throws Exception {
        mvc.perform(post("/api/v1/ops/bills/runs").with(staff("BILLING_OFFICER")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"year\":2026,\"month\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.month").value(notNullValue()));
        verifyNoInteractions(billing);
    }

    @Test
    void recentRunsAreListed() throws Exception {
        mvc.perform(get("/api/v1/ops/bills/runs").with(staff("BILLING_OFFICER"))).andExpect(status().isOk());

        verify(store).runs(20);
    }

    @Test
    void anAdjustmentValidatesItsTypeAmountAndReason() throws Exception {
        mvc.perform(post("/api/v1/ops/bills/" + UUID.randomUUID() + "/adjustments").with(staff("BILLING_OFFICER"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"noteType\":\"REFUND\",\"amount\":0,\"reason\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.noteType").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.amount").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.reason").value(notNullValue()));
        mvc.perform(post("/api/v1/ops/bills/" + UUID.randomUUID() + "/adjustments").with(staff("BILLING_OFFICER"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"noteType\":\"CREDIT\",\"amount\":10.005,\"reason\":\"Goodwill\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.amount").value(notNullValue()));
        verifyNoInteractions(billing);
    }

    @Test
    void aValidAdjustmentAnswers201WithTheUpdatedBill() throws Exception {
        var bill = bill(ACCOUNT.id(), "ISSUED");
        when(billing.adjust(eq(bill.id()), eq("CREDIT"), eq(new BigDecimal("25.50")), eq("Goodwill"), eq(STAFF),
                eq("SUPER_ADMIN"), any())).thenReturn(bill);
        when(accounts.servicePoint(METER)).thenReturn(point());

        mvc.perform(post("/api/v1/ops/bills/" + bill.id() + "/adjustments").with(staff("SUPER_ADMIN"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"noteType\":\"CREDIT\",\"amount\":25.50,\"reason\":\"Goodwill\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.bill.id").value(bill.id().toString()));
    }

    @Test
    void theOpsLedgerLimitDefaultsTo100AndIsKeptAboveZero() throws Exception {
        UUID account = UUID.randomUUID();

        mvc.perform(get("/api/v1/ops/consumers/" + account + "/ledger").with(staff("SUPPORT_AGENT")))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/ops/consumers/" + account + "/ledger").param("limit", "-5")
                        .with(staff("SUPPORT_AGENT")))
                .andExpect(status().isOk());

        verify(store).ledger(account, 100);
        verify(store).ledger(account, 1);
    }

    // ----- Roles -----

    @Test
    void supportAgentsCannotGenerateBills() throws Exception {
        mvc.perform(post("/api/v1/ops/bills/generate").with(staff("SUPPORT_AGENT"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"meterId\":\"" + METER + "\",\"year\":2026,\"month\":5}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("Access to this resource is denied."))
                .andExpect(jsonPath("$.instance").value("/api/v1/ops/bills/generate"));
        verifyNoInteractions(billing);
    }

    @Test
    void customersCannotReadOperationsBills() throws Exception {
        mvc.perform(get("/api/v1/ops/bills/" + UUID.randomUUID()).with(customer()))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        verifyNoInteractions(store);
    }

    @Test
    void anonymousCallersGetA401Problem() throws Exception {
        mvc.perform(get("/api/v1/bills/summary"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.detail").value("Authentication is required for this resource."));
    }

    private static BillingStore.BillRow bill(UUID owner, String status) {
        BigDecimal zero = BigDecimal.ZERO;
        BigDecimal paid = status.equals("PAID") ? new BigDecimal("2400.00") : zero;
        // A due date far in the future keeps the accrued late fee at zero whatever day the test runs.
        return new BillingStore.BillRow(UUID.randomUUID(), "INV-SLICE-01", owner, METER, UUID.randomUUID(), null, 2026,
                5, LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 31), 744, new BigDecimal("300"), zero, zero, zero,
                new BigDecimal("300"), new BigDecimal("1950.00"), zero, new BigDecimal("450.00"), zero, zero, zero,
                new BigDecimal("2400.00"), zero, zero, zero, paid, LocalDate.of(2026, 6, 1), LocalDate.of(2099, 12, 31),
                status, null, null, 0, "RES-1", 2, "Residential", new BigDecimal("0.05"), new BigDecimal("10.00"), 3,
                null);
    }

    private static AccountDirectory.ServicePoint point() {
        return new AccountDirectory.ServicePoint(METER, "MTR-SLICE-1", "DOMESTIC", new BigDecimal("5"), false, null,
                "ACTIVE", UUID.randomUUID(), "Home", "12 MG Road", "Pune", "Maharashtra", "411001", "West", null,
                ACCOUNT);
    }

    private static JwtRequestPostProcessor customer() {
        return jwt().jwt(token -> token.subject(USER.toString()).claim("role", "CUSTOMER"))
                .authorities(new SimpleGrantedAuthority("ROLE_CUSTOMER"));
    }

    private static JwtRequestPostProcessor staff(String role) {
        return jwt().jwt(token -> token.subject(STAFF.toString()).claim("role", role))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }
}
