package com.powerbill.analytics.internal;

import static org.hamcrest.Matchers.notNullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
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
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.powerbill.common.WebSliceSupport;
import com.powerbill.consumer.AccountDirectory;
import com.powerbill.consumer.AccountDirectory.ServicePoint;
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
import tools.jackson.databind.json.JsonMapper;

/**
 * The analytics and assistant endpoints at the controller boundary: meter selection, per-user throttling with
 * Retry-After, chat validation, role rules and RFC 7807 problem bodies.
 */
@WebMvcTest(AnalyticsController.class)
@Import(WebSliceSupport.class)
class AnalyticsControllerSliceTests {
    private static final UUID USER = UUID.randomUUID();
    private static final UUID STAFF = UUID.randomUUID();
    private static final AccountDirectory.Account ACCOUNT = new AccountDirectory.Account(UUID.randomUUID(), USER,
            "PB-TEST-04", "Sana Kapoor", "RESIDENTIAL", "sana@example.test", "9000000011", "ACTIVE", null);
    private static final ServicePoint HOME = point("MTR-HOME");
    private static final ServicePoint SHOP = point("MTR-SHOP");

    @Autowired MockMvc mvc;
    @MockitoBean AnalyticsService analytics;
    @MockitoBean ForecastService forecasts;
    @MockitoBean AiService ai;
    @MockitoBean AccountDirectory accounts;
    @MockitoBean AiThrottle throttle;

    @Test
    void theOverviewUsesTheFirstMeterWhenNoneIsChosen() throws Exception {
        signedIn();

        mvc.perform(get("/api/v1/analytics/consumer/overview").with(customer())).andExpect(status().isOk());

        verify(analytics).overview(eq(ACCOUNT), eq(HOME), any());
    }

    @Test
    void theOverviewOfAMeterOutsideTheAccountIs404() throws Exception {
        signedIn();

        mvc.perform(get("/api/v1/analytics/consumer/overview").param("meterId", UUID.randomUUID().toString())
                        .with(customer()).header("X-Request-Id", "slice-test"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Meter was not found."))
                .andExpect(jsonPath("$.correlationId").value("slice-test"));
        verifyNoInteractions(analytics);
    }

    @Test
    void aUserWithoutAConsumerAccountIs404() throws Exception {
        when(accounts.accountForUser(USER)).thenReturn(Optional.empty());

        mvc.perform(get("/api/v1/analytics/consumer/overview").with(customer()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("Consumer account was not found."));
    }

    @Test
    void aForecastIsThrottledPerUserAndUsesTheChosenMeterAndCorrelationId() throws Exception {
        signedIn();

        mvc.perform(get("/api/v1/ai/forecast/" + SHOP.meterId()).with(customer()).header("X-Request-Id", "slice-test"))
                .andExpect(status().isOk());

        verify(throttle).acquire("forecast", USER, AiThrottle.FORECAST_PER_MINUTE);
        verify(forecasts).forecast(eq(SHOP), any(), eq("slice-test"));
    }

    @Test
    void aThrottledCallerGets429WithRetryAfter() throws Exception {
        doThrow(new AiThrottle.TooManyRequests(7)).when(throttle).acquire(eq("forecast"), eq(USER), anyInt());

        mvc.perform(get("/api/v1/ai/forecast/" + HOME.meterId()).with(customer()))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "7"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Too many assistant requests. Try again shortly."));
        verifyNoInteractions(forecasts, accounts);
    }

    @Test
    void aChatMessageMustBePresentAndShort() throws Exception {
        mvc.perform(chat("{\"message\":\"  \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("One or more fields are invalid."))
                .andExpect(jsonPath("$.fieldErrors.message").value(notNullValue()));
        mvc.perform(chat("{\"message\":\"" + "x".repeat(1001) + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.message").value(notNullValue()));
        verifyNoInteractions(ai, throttle);
    }

    @Test
    void aChatHistoryLongerThanTwentyTurnsIsRejected() throws Exception {
        String turns = String.join(",", java.util.Collections.nCopies(21, "{\"role\":\"user\",\"content\":\"hi\"}"));

        mvc.perform(chat("{\"message\":\"Hello\",\"history\":[" + turns + "]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.history").value(notNullValue()));
        verifyNoInteractions(ai);
    }

    @Test
    void aChatIsThrottledThenAnsweredForTheChosenMeterWithATrimmedMessage() throws Exception {
        signedIn();
        when(ai.chat(eq(ACCOUNT), eq(SHOP), eq("Why so high?"), any(), eq("slice-test")))
                .thenReturn(JsonMapper.builder().build().createObjectNode().put("reply", "Peak hours."));

        mvc.perform(chat("{\"message\":\"  Why so high?  \",\"meterId\":\"" + SHOP.meterId() + "\","
                        + "\"history\":[{\"role\":\"user\",\"content\":\"hi\"}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reply").value("Peak hours."));
        verify(throttle).acquire("assistant", USER, AiThrottle.ASSISTANT_PER_MINUTE);
    }

    @Test
    void anUnavailableAssistantAnswers503() throws Exception {
        signedIn();
        when(ai.chat(any(), any(), anyString(), any(), any()))
                .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "The energy assistant is unavailable."));

        mvc.perform(chat("{\"message\":\"Hello\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.detail").value("The energy assistant is unavailable."));
    }

    @Test
    void staffReadTheExecutiveDashboardButCustomersCannot() throws Exception {
        mvc.perform(get("/api/v1/ops/analytics/executive").with(staff("FIELD_ENGINEER"))).andExpect(status().isOk());
        verify(analytics).executive();

        mvc.perform(get("/api/v1/ops/analytics/executive").with(customer()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("Access to this resource is denied."))
                .andExpect(jsonPath("$.instance").value("/api/v1/ops/analytics/executive"));
    }

    @Test
    void triageIsThrottledPerAgentAndPassesTheCorrelationId() throws Exception {
        UUID complaint = UUID.randomUUID();
        when(ai.triage(complaint, "slice-test"))
                .thenReturn(JsonMapper.builder().build().createObjectNode().put("category", "BILLING"));

        mvc.perform(post("/api/v1/ops/ai/complaints/" + complaint + "/triage").with(staff("SUPPORT_AGENT"))
                        .header("X-Request-Id", "slice-test"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.category").value("BILLING"));
        verify(throttle).acquire("assistant", STAFF, AiThrottle.ASSISTANT_PER_MINUTE);
    }

    @Test
    void billingOfficersCannotUseTriage() throws Exception {
        mvc.perform(post("/api/v1/ops/ai/complaints/" + UUID.randomUUID() + "/triage").with(staff("BILLING_OFFICER")))
                .andExpect(status().isForbidden());
        verifyNoInteractions(ai, throttle);
    }

    @Test
    void staffCannotUseTheCustomerAssistant() throws Exception {
        mvc.perform(post("/api/v1/ai/copilot/chat").with(staff("SUPPORT_AGENT")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"Hello\"}"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(ai, throttle);
    }

    @Test
    void anonymousCallersGetA401Problem() throws Exception {
        mvc.perform(get("/api/v1/analytics/consumer/overview"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Authentication is required for this resource."));
    }

    private void signedIn() {
        when(accounts.accountForUser(USER)).thenReturn(Optional.of(ACCOUNT));
        when(accounts.servicePoints(ACCOUNT.id())).thenReturn(List.of(HOME, SHOP));
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder chat(String body) {
        return post("/api/v1/ai/copilot/chat").with(customer()).contentType(MediaType.APPLICATION_JSON).content(body)
                .header("X-Request-Id", "slice-test");
    }

    private static ServicePoint point(String serial) {
        return new ServicePoint(UUID.randomUUID(), serial, "DOMESTIC", new BigDecimal("5"), false, null, "ACTIVE",
                UUID.randomUUID(), "Home", "1 Road", "Pune", "Maharashtra", "411001", "West", null, ACCOUNT);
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
