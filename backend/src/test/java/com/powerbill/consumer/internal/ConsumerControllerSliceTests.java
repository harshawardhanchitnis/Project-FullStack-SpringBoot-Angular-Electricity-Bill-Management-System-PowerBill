package com.powerbill.consumer.internal;

import static org.hamcrest.Matchers.notNullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import com.powerbill.common.WebSliceSupport;
import com.powerbill.consumer.MeterDirectory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

/** Request validation, role checks and RFC 7807 problem bodies for the customer and ops consumer endpoints. */
@WebMvcTest(ConsumerController.class)
@Import(WebSliceSupport.class)
class ConsumerControllerSliceTests {
    private static final UUID CUSTOMER = UUID.randomUUID();
    private static final ConsumerStore.Account ACCOUNT = new ConsumerStore.Account(UUID.randomUUID(), CUSTOMER,
            "PB-TEST-0001", "Ananya Kulkarni", "RESIDENTIAL", "ananya@example.test", "9876543210", "ACTIVE", false,
            null, OffsetDateTime.parse("2026-01-15T10:00:00Z"), 1);
    private static final String REGISTRATION = """
            {"email":"ananya@example.test","password":"a-long-password-1","fullName":"Ananya Kulkarni",
             "mobileNumber":"9876543210","premise":{"label":"Home","addressLine":"12 MG Road","city":"Pune",
             "state":"Maharashtra","pincode":"411001","regionZone":"PUNE-WEST"}}
            """;

    @Autowired MockMvc mvc;
    @MockitoBean ConsumerService consumers;

    @Test
    void registrationAnswersTheSameAcceptedMessageForAnyValidRequest() throws Exception {
        mvc.perform(post("/api/v1/auth/register").contentType(MediaType.APPLICATION_JSON).content(REGISTRATION))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.message").value("Check your email to finish creating your account."));
        verify(consumers).registerSelf(any(), any());
    }

    @Test
    void registrationReportsInvalidAndNestedPremiseFields() throws Exception {
        mvc.perform(post("/api/v1/auth/register").header("X-Request-Id", "consumer-slice")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"nope","password":"short","fullName":"Ananya","mobileNumber":"5555555555",
                                 "premise":{"label":"Home","addressLine":"12 MG Road","city":"Pune",
                                 "state":"Maharashtra","pincode":"011001","regionZone":"PUNE-WEST"}}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.detail").value("One or more fields are invalid."))
                .andExpect(jsonPath("$.fieldErrors.email").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.password").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.mobileNumber").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors['premise.pincode']").value(notNullValue()))
                .andExpect(jsonPath("$.correlationId").value("consumer-slice"));
        verifyNoInteractions(consumers);
    }

    @Test
    void aCustomerReadsTheirOwnAccountDetails() throws Exception {
        when(consumers.self(CUSTOMER)).thenReturn(ACCOUNT);
        when(consumers.details(ACCOUNT)).thenReturn(new ConsumerService.Details(ACCOUNT, List.of(), List.of()));

        mvc.perform(get("/api/v1/consumers/me").with(user(CUSTOMER, "CUSTOMER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.account.consumerNumber").value("PB-TEST-0001"));
    }

    @Test
    void customerEndpointsNeedACustomerToken() throws Exception {
        mvc.perform(get("/api/v1/consumers/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.detail").value("Authentication is required for this resource."));
        mvc.perform(get("/api/v1/consumers/me").with(user(UUID.randomUUID(), "BILLING_OFFICER")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("Access to this resource is denied."))
                .andExpect(jsonPath("$.instance").value("/api/v1/consumers/me"));
        verifyNoInteractions(consumers);
    }

    @Test
    void autoPayNeedsBothTheFlagAndTheVersion() throws Exception {
        mvc.perform(patch("/api/v1/consumers/me/auto-pay").with(user(CUSTOMER, "CUSTOMER"))
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.enabled").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.version").value(notNullValue()));
        verifyNoInteractions(consumers);
    }

    @Test
    void autoPayConflictsBecomeProblemBodies() throws Exception {
        when(consumers.self(CUSTOMER)).thenReturn(ACCOUNT);
        when(consumers.autoPay(eq(ACCOUNT), any(), any(), any())).thenThrow(new ResponseStatusException(
                HttpStatus.CONFLICT, "Auto-pay can only be turned on while the account is active."));

        mvc.perform(patch("/api/v1/consumers/me/auto-pay").with(user(CUSTOMER, "CUSTOMER"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":true,\"version\":1}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("Auto-pay can only be turned on while the account is active."));
    }

    @Test
    void onlyCustomersCanReadAMeterById() throws Exception {
        UUID meterId = UUID.randomUUID();
        when(consumers.customerMeter(CUSTOMER, meterId)).thenReturn(new MeterDirectory.Meter(meterId,
                UUID.randomUUID(), "M-TEST", "DOMESTIC", new BigDecimal("5"), false, null, null, "ACTIVE",
                OffsetDateTime.parse("2026-01-15T10:00:00Z"), 0));

        mvc.perform(get("/api/v1/meters/" + meterId).with(user(UUID.randomUUID(), "FIELD_ENGINEER")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("Access to this resource is denied."));
        mvc.perform(get("/api/v1/meters/" + meterId).with(user(CUSTOMER, "CUSTOMER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.meterSerial").value("M-TEST"));
    }

    @Test
    void opsSearchUsesDefaultFiltersAndPassesServiceErrorsThrough() throws Exception {
        when(consumers.search("", null, null, 0, 20)).thenReturn(new ConsumerStore.Page(List.of(ACCOUNT), 0, 20, 1));
        when(consumers.search("", "PLANET", null, 0, 20)).thenThrow(new ResponseStatusException(
                HttpStatus.BAD_REQUEST, "Invalid consumer filters or paging."));

        mvc.perform(get("/api/v1/ops/consumers").with(user(UUID.randomUUID(), "SUPPORT_AGENT")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1));
        mvc.perform(get("/api/v1/ops/consumers").param("type", "PLANET").with(user(UUID.randomUUID(), "SUPER_ADMIN")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Invalid consumer filters or paging."));
    }

    @Test
    void fieldEngineersCannotUseTheOpsConsumerEndpoints() throws Exception {
        mvc.perform(get("/api/v1/ops/consumers").with(user(UUID.randomUUID(), "FIELD_ENGINEER")))
                .andExpect(status().isForbidden());
        verifyNoInteractions(consumers);
    }

    @Test
    void opsRegistrationNeedsACustomerAndAKnownAccountType() throws Exception {
        mvc.perform(post("/api/v1/ops/consumers").with(user(UUID.randomUUID(), "BILLING_OFFICER"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"accountType\":\"PLANET\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.customer").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.accountType").value(notNullValue()));
        verifyNoInteractions(consumers);
    }

    @Test
    void opsRegistrationAnswers201WithTheNewAccount() throws Exception {
        UUID staff = UUID.randomUUID();
        when(consumers.register(any(), eq("COMMERCIAL"), eq(new ConsumerService.Actor(staff, "BILLING_OFFICER")),
                any())).thenReturn(new ConsumerService.Details(ACCOUNT, List.of(), List.of()));

        mvc.perform(post("/api/v1/ops/consumers").with(user(staff, "BILLING_OFFICER"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"customer\":" + REGISTRATION + ",\"accountType\":\"COMMERCIAL\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.account.id").value(ACCOUNT.id().toString()));
    }

    @Test
    void aStatusChangeNeedsAKnownStatusAndAVersion() throws Exception {
        mvc.perform(patch("/api/v1/ops/consumers/" + UUID.randomUUID() + "/status")
                        .with(user(UUID.randomUUID(), "SUPPORT_AGENT")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"CLOSED\",\"version\":-1}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.status").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.version").value(notNullValue()));
        verifyNoInteractions(consumers);
    }

    @Test
    void aMeterNeedsAPremiseAndAPositiveLoad() throws Exception {
        mvc.perform(post("/api/v1/ops/consumers/" + UUID.randomUUID() + "/meters")
                        .with(user(UUID.randomUUID(), "BILLING_OFFICER")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"connectionType\":\"DOMESTIC\",\"sanctionedLoadKw\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.premiseId").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.sanctionedLoadKw").value(notNullValue()));
        verifyNoInteractions(consumers);
    }

    @Test
    void aMalformedAccountIdIsABadRequest() throws Exception {
        mvc.perform(get("/api/v1/ops/consumers/not-a-uuid").with(user(UUID.randomUUID(), "SUPPORT_AGENT")))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        verifyNoInteractions(consumers);
    }

    @Test
    void unexpectedFailuresHideTheirDetailsButDeliberateUnavailabilityKeepsIt() throws Exception {
        UUID broken = UUID.randomUUID();
        when(consumers.account(broken)).thenThrow(new IllegalStateException("row for ananya@example.test vanished"));
        UUID busy = UUID.randomUUID();
        when(consumers.account(busy)).thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "The consumer directory is busy."));
        UUID failing = UUID.randomUUID();
        when(consumers.account(failing)).thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                "Upstream said ananya@example.test is invalid."));

        mvc.perform(get("/api/v1/ops/consumers/" + broken).with(user(UUID.randomUUID(), "SUPPORT_AGENT")))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.detail").value("The server could not complete the request."));
        mvc.perform(get("/api/v1/ops/consumers/" + busy).with(user(UUID.randomUUID(), "SUPPORT_AGENT")))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.detail").value("The consumer directory is busy."))
                .andExpect(header().string("Cache-Control", "no-store"));
        mvc.perform(get("/api/v1/ops/consumers/" + failing).with(user(UUID.randomUUID(), "SUPPORT_AGENT")))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.detail").value("The server could not complete the request."));
    }

    private static JwtRequestPostProcessor user(UUID id, String role) {
        return jwt().jwt(token -> token.subject(id.toString()).claim("role", role))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }
}
