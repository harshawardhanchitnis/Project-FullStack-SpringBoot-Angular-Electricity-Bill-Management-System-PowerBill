package com.powerbill.payment.internal;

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
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Request validation, enum parsing and RFC 7807 problem bodies for the payment endpoints. */
@WebMvcTest(PaymentController.class)
@Import(WebSliceSupport.class)
class PaymentControllerSliceTests {
    private static final UUID USER = UUID.randomUUID();
    private static final AccountDirectory.Account ACCOUNT = new AccountDirectory.Account(UUID.randomUUID(), USER,
            "PB-TEST-01", "Ananya Kulkarni", "RESIDENTIAL", "ananya@example.test", "9000000001", "ACTIVE", null);

    @Autowired MockMvc mvc;
    @MockitoBean PaymentService payments;
    @MockitoBean SandboxGateway sandbox;
    @MockitoBean PaymentSettlement settlement;
    @MockitoBean AccountDirectory accounts;
    @MockitoBean AutoPayService autoPay;

    @Test
    void checkoutWithoutBillsAnswersAProblemWithFieldErrors() throws Exception {
        mvc.perform(checkout("{\"billIds\":[],\"paymentMethod\":\"UPI\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.detail").value("One or more fields are invalid."))
                .andExpect(jsonPath("$.fieldErrors.billIds").value(notNullValue()))
                .andExpect(jsonPath("$.correlationId").value("slice-test"));
        verifyNoInteractions(payments);
    }

    @Test
    void checkoutWithAnUnknownPaymentMethodAnswersAProblemWithoutCallingTheService() throws Exception {
        mvc.perform(checkout("{\"billIds\":[\"" + UUID.randomUUID() + "\"],\"paymentMethod\":\"CASH\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400));
        verifyNoInteractions(payments);
    }

    @Test
    void checkoutRefusesTheAutoPayMethodForCustomers() throws Exception {
        mvc.perform(checkout("{\"billIds\":[\"" + UUID.randomUUID() + "\"],\"paymentMethod\":\"AUTO_PAY\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Select UPI, card or net banking."));
        verifyNoInteractions(payments);
    }

    @Test
    void checkoutRequiresAUuidIdempotencyKey() throws Exception {
        mvc.perform(post("/api/v1/payments/checkout").with(customer()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"billIds\":[\"" + UUID.randomUUID() + "\"],\"paymentMethod\":\"UPI\"}")
                        .header("Idempotency-Key", "not-a-uuid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Send a UUID Idempotency-Key header."));
        verifyNoInteractions(payments);
    }

    @Test
    void checkoutAnswers201ForANewPaymentAnd200ForAReplayWithTheEnumNamesOnTheWire() throws Exception {
        UUID bill = UUID.randomUUID();
        when(accounts.accountForUser(USER)).thenReturn(Optional.of(ACCOUNT));
        var created = payment(PaymentStatus.INITIATED, PaymentMethod.NET_BANKING);
        when(payments.checkout(eq(ACCOUNT), eq(USER), eq(List.of(bill)), eq(PaymentMethod.NET_BANKING), any(), any(),
                any(), any())).thenReturn(new PaymentService.Checkout(created, false),
                new PaymentService.Checkout(created, true));
        String body = "{\"billIds\":[\"" + bill + "\"],\"paymentMethod\":\"NET_BANKING\"}";

        mvc.perform(checkout(body))
                .andExpect(status().isCreated())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.status").value("INITIATED"))
                .andExpect(jsonPath("$.paymentMethod").value("NET_BANKING"));
        mvc.perform(checkout(body)).andExpect(status().isOk());
    }

    @Test
    void checkoutAnswers404WhenTheUserHasNoConsumerAccount() throws Exception {
        when(accounts.accountForUser(USER)).thenReturn(Optional.empty());

        mvc.perform(checkout("{\"billIds\":[\"" + UUID.randomUUID() + "\"],\"paymentMethod\":\"UPI\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("Consumer account was not found."));
    }

    @Test
    void sandboxConfirmationRejectsAnOutcomeOtherThanSucceededOrFailed() throws Exception {
        mvc.perform(confirm("{\"outcome\":\"PENDING\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        verifyNoInteractions(sandbox);
    }

    @Test
    void sandboxConfirmationRequiresAnOutcome() throws Exception {
        mvc.perform(confirm("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.outcome").value(notNullValue()));
        verifyNoInteractions(sandbox);
    }

    @Test
    void sandboxConfirmationPassesTheParsedOutcome() throws Exception {
        UUID id = UUID.randomUUID();
        when(accounts.accountForUser(USER)).thenReturn(Optional.of(ACCOUNT));
        when(sandbox.confirm(eq(ACCOUNT.id()), eq(id), eq(SandboxGateway.Outcome.FAILED), any()))
                .thenReturn(payment(PaymentStatus.FAILED, PaymentMethod.UPI));

        mvc.perform(post("/api/v1/payments/sandbox/" + id + "/confirm").with(customer())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"outcome\":\"FAILED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"));
    }

    @Test
    void opsLedgerRejectsAnUnknownStatusFilter() throws Exception {
        mvc.perform(get("/api/v1/ops/payments").param("status", "PAID").with(staff("BILLING_OFFICER")))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400));
        verifyNoInteractions(payments);
    }

    @Test
    void opsLedgerFiltersByTheParsedStatus() throws Exception {
        when(payments.page(null, PaymentStatus.EXPIRED, 2, 10)).thenReturn(new PaymentStore.Page<>(List.of(), 2, 10, 0));

        mvc.perform(get("/api/v1/ops/payments").param("status", "EXPIRED").param("page", "2").param("size", "10")
                        .with(staff("SUPER_ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(2))
                .andExpect(jsonPath("$.size").value(10))
                .andExpect(jsonPath("$.totalElements").value(0));
        verify(payments).page(null, PaymentStatus.EXPIRED, 2, 10);
    }

    @Test
    void historyRejectsAPageSizeAboveOneHundred() throws Exception {
        when(accounts.accountForUser(USER)).thenReturn(Optional.of(ACCOUNT));

        mvc.perform(get("/api/v1/payments").param("size", "101").with(customer()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Invalid page or size."));
    }

    @Test
    void customersCannotReadTheOpsLedger() throws Exception {
        mvc.perform(get("/api/v1/ops/payments").with(customer()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("Access to this resource is denied."))
                .andExpect(jsonPath("$.instance").value("/api/v1/ops/payments"));
    }

    @Test
    void anonymousCallersGetA401Problem() throws Exception {
        mvc.perform(get("/api/v1/payments"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Authentication is required for this resource."));
    }

    @Test
    void receiptIsRefusedUntilThePaymentSucceeds() throws Exception {
        UUID id = UUID.randomUUID();
        when(accounts.accountForUser(USER)).thenReturn(Optional.of(ACCOUNT));
        when(payments.view(any())).thenReturn(payment(PaymentStatus.PENDING, PaymentMethod.UPI));

        mvc.perform(get("/api/v1/payments/" + id + "/receipt/pdf").with(customer()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("A receipt is available after the payment succeeds."));
    }

    @Test
    void receiptIsAPdfOnceThePaymentSucceeds() throws Exception {
        UUID id = UUID.randomUUID();
        when(accounts.accountForUser(USER)).thenReturn(Optional.of(ACCOUNT));
        var settled = payment(PaymentStatus.SUCCEEDED, PaymentMethod.CREDIT_CARD);
        when(payments.view(any())).thenReturn(settled);

        mvc.perform(get("/api/v1/payments/" + id + "/receipt/pdf").with(customer()))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_PDF))
                .andExpect(header().string("Content-Disposition",
                        containsString(settled.paymentReference() + ".pdf")));
    }

    private MockHttpServletRequestBuilder checkout(String body) {
        return post("/api/v1/payments/checkout").with(customer()).contentType(MediaType.APPLICATION_JSON)
                .content(body).header("Idempotency-Key", UUID.randomUUID().toString())
                .header("X-Request-Id", "slice-test");
    }

    private MockHttpServletRequestBuilder confirm(String body) {
        return post("/api/v1/payments/sandbox/" + UUID.randomUUID() + "/confirm").with(customer())
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private static JwtRequestPostProcessor customer() {
        return jwt().jwt(token -> token.subject(USER.toString()).claim("role", "CUSTOMER"))
                .authorities(new SimpleGrantedAuthority("ROLE_CUSTOMER"));
    }

    private static JwtRequestPostProcessor staff(String role) {
        return jwt().jwt(token -> token.subject(UUID.randomUUID().toString()).claim("role", role))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }

    /** A payment without a gateway payment ID or verified signature, so the receipt prints its fallbacks. */
    private static PaymentService.Payment payment(PaymentStatus status, PaymentMethod method) {
        var now = OffsetDateTime.now();
        return new PaymentService.Payment(UUID.randomUUID(), "PAY-SLICE0001", status, new BigDecimal("1250.00"), "INR",
                method, "SANDBOX", "sbx_order_1", null, false, null, now, now.plusMinutes(30), now,
                List.of(new PaymentStore.Allocation(UUID.randomUUID(), "INV-202605-TEST", new BigDecimal("1200.00"),
                        new BigDecimal("50.00"))));
    }
}
