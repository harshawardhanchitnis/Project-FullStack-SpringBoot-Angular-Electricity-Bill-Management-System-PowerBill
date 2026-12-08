package com.powerbill.tariff.internal;

import static java.math.BigDecimal.ZERO;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.UUID;

import com.powerbill.common.WebSliceSupport;
import com.powerbill.tariff.TariffPlan;
import com.powerbill.tariff.TariffPlan.SolarPolicy;
import com.powerbill.tariff.TariffPricing.Quote;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.server.ResponseStatusException;

/** Draft and simulation validation, role checks and RFC 7807 problem bodies for the tariff endpoints. */
@WebMvcTest(TariffController.class)
@Import(WebSliceSupport.class)
class TariffControllerSliceTests {
    private static final UUID USER = UUID.randomUUID();
    private static final String DRAFT = """
            {"code":"DOM-2099","name":"Domestic 2099","connectionType":"DOMESTIC","effectiveFrom":"2099-04-01",
             "effectiveTo":null,"fixedChargePerKw":10,"facPerKwh":0.25,"electricityDutyPct":16,"gstPct":0,
             "solarExportRatePerKwh":3,"solarPolicy":"CARRY_FORWARD","lateFeeDailyPct":0.05,"lateFeeCapPct":5,
             "graceDays":15,
             "slabs":[{"fromKwh":0,"untilKwh":100,"ratePerKwh":3},{"fromKwh":100,"untilKwh":null,"ratePerKwh":5}],
             "windows":[{"name":"NORMAL","startHour":0,"endHour":24,"rateMultiplier":1}]}
            """;

    @Autowired MockMvc mvc;
    @MockitoBean TariffService tariffs;

    // ----- Drafts -----

    @Test
    void createWithAnInvalidDraftAnswersAProblemWithFieldErrors() throws Exception {
        String body = DRAFT.replace("\"DOM-2099\"", "\"dom 2099\"").replace("\"DOMESTIC\"", "\"RURAL\"")
                .replace("\"graceDays\":15", "\"graceDays\":400").replace("\"gstPct\":0", "\"gstPct\":101");

        mvc.perform(create(body))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.detail").value("One or more fields are invalid."))
                .andExpect(jsonPath("$.fieldErrors.code").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.connectionType").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.graceDays").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.gstPct").value(notNullValue()))
                .andExpect(jsonPath("$.correlationId").value("slice-test"));
        verifyNoInteractions(tariffs);
    }

    @Test
    void createValidatesEachSlabAndWindow() throws Exception {
        String body = DRAFT.replace("{\"fromKwh\":0,\"untilKwh\":100,\"ratePerKwh\":3}",
                        "{\"fromKwh\":-1,\"untilKwh\":100,\"ratePerKwh\":3}")
                .replace("{\"name\":\"NORMAL\",\"startHour\":0,\"endHour\":24,\"rateMultiplier\":1}",
                        "{\"name\":\"NIGHT\",\"startHour\":0,\"endHour\":25,\"rateMultiplier\":1}");

        mvc.perform(create(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors['slabs[0].fromKwh']").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors['windows[0].name']").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors['windows[0].endHour']").value(notNullValue()))
                .andExpect(jsonPath("$.correlationId").value("slice-test"));
        verifyNoInteractions(tariffs);
    }

    @Test
    void createNeedsAtLeastOneSlabAndWindow() throws Exception {
        String body = DRAFT.substring(0, DRAFT.indexOf("\"slabs\"")) + "\"slabs\":[],\"windows\":[]}";

        mvc.perform(create(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.slabs").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.windows").value(notNullValue()));
        verifyNoInteractions(tariffs);
    }

    @Test
    void createWithAnUnknownSolarPolicyAnswersA400Problem() throws Exception {
        mvc.perform(create(DRAFT.replace("CARRY_FORWARD", "SELL_TO_GRID")))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.correlationId").value("slice-test"));
        verifyNoInteractions(tariffs);
    }

    @Test
    void createAnswers201WithTheNewDraft() throws Exception {
        when(tariffs.create(any(), any(), any())).thenReturn(plan(false));

        mvc.perform(create(DRAFT))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").value("DOM-2099"))
                .andExpect(jsonPath("$.active").value(false))
                .andExpect(jsonPath("$.effectiveFrom").value("2099-04-01"));

        var draft = ArgumentCaptor.forClass(TariffRequests.Draft.class);
        verify(tariffs).create(draft.capture(), any(), any());
        assertThat(draft.getValue().slabs()).hasSize(2);
        assertThat(draft.getValue().slabs().get(1).untilKwh()).isNull();
        assertThat(draft.getValue().solarPolicy()).isEqualTo(SolarPolicy.CARRY_FORWARD);
    }

    @Test
    void updatePassesTheServiceConflictAsAProblem() throws Exception {
        UUID id = UUID.randomUUID();
        when(tariffs.update(eq(id), any(), any(), any())).thenThrow(new ResponseStatusException(HttpStatus.CONFLICT,
                "Only unpublished drafts can be edited. Keep the existing code and connection category."));

        mvc.perform(put("/api/v1/ops/tariffs/" + id).with(staff("SUPER_ADMIN")).contentType(MediaType.APPLICATION_JSON)
                        .content(DRAFT).header("X-Request-Id", "slice-test"))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.detail").value(
                        "Only unpublished drafts can be edited. Keep the existing code and connection category."))
                .andExpect(jsonPath("$.correlationId").value("slice-test"));
    }

    @Test
    void activateReturnsThePublishedVersion() throws Exception {
        UUID id = UUID.randomUUID();
        when(tariffs.activate(eq(id), any(), any())).thenReturn(plan(true));

        mvc.perform(patch("/api/v1/ops/tariffs/" + id + "/activate").with(staff("BILLING_OFFICER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(true));
    }

    @Test
    void customersCannotManageTariffs() throws Exception {
        mvc.perform(post("/api/v1/ops/tariffs").with(customer()).contentType(MediaType.APPLICATION_JSON).content(DRAFT))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Access to this resource is denied."))
                .andExpect(jsonPath("$.instance").value("/api/v1/ops/tariffs"));
        verifyNoInteractions(tariffs);
    }

    @Test
    void fieldEngineersCannotListAllTariffVersions() throws Exception {
        mvc.perform(get("/api/v1/ops/tariffs").with(staff("FIELD_ENGINEER")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("Access to this resource is denied."));
        verifyNoInteractions(tariffs);
    }

    @Test
    void staffListAllTariffVersions() throws Exception {
        when(tariffs.all()).thenReturn(List.of(plan(true), plan(false)));

        mvc.perform(get("/api/v1/ops/tariffs").with(staff("BILLING_OFFICER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));
    }

    // ----- Published tariffs and simulation -----

    @Test
    void anySignedInUserCanReadTheActiveTariffs() throws Exception {
        when(tariffs.active()).thenReturn(List.of(plan(true)));

        mvc.perform(get("/api/v1/tariffs").with(staff("SUPPORT_AGENT")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].slabs.length()").value(2))
                .andExpect(jsonPath("$[0].windows[0].name").value("NORMAL"));
    }

    @Test
    void anonymousCallersGetA401Problem() throws Exception {
        mvc.perform(get("/api/v1/tariffs"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Authentication is required for this resource."));
        verifyNoInteractions(tariffs);
    }

    @Test
    void simulationNeedsAMeterAndBoundedInputs() throws Exception {
        mvc.perform(simulate("{\"loadShiftPct\":120,\"rooftopSolarKw\":-1,\"installedCostInr\":10.005}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("One or more fields are invalid."))
                .andExpect(jsonPath("$.fieldErrors.meterId").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.loadShiftPct").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.rooftopSolarKw").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.installedCostInr").value(notNullValue()))
                .andExpect(jsonPath("$.correlationId").value("slice-test"));
        verifyNoInteractions(tariffs);
    }

    @Test
    void simulationRejectsAMonthThatIsNotYearAndMonth() throws Exception {
        mvc.perform(simulate("{\"meterId\":\"" + UUID.randomUUID() + "\",\"month\":\"January\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        verifyNoInteractions(tariffs);
    }

    @Test
    void simulationPassesTheSignedInCustomerAndTheParsedMonth() throws Exception {
        UUID meter = UUID.randomUUID();
        var quote = new Quote(new BigDecimal("744"), ZERO, new BigDecimal("744"), ZERO, ZERO, new BigDecimal("4500.00"),
                List.of());
        when(tariffs.simulate(eq(USER), any())).thenReturn(new TariffService.SimulationResult(YearMonth.of(2025, 1),
                UUID.randomUUID(), 744, quote, quote, ZERO, null));

        mvc.perform(simulate("{\"meterId\":\"" + meter + "\",\"month\":\"2025-01\",\"loadShiftPct\":20}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.month").value("2025-01"))
                .andExpect(jsonPath("$.intervalCount").value(744));

        var input = ArgumentCaptor.forClass(TariffRequests.Simulation.class);
        verify(tariffs).simulate(eq(USER), input.capture());
        assertThat(input.getValue().meterId()).isEqualTo(meter);
        assertThat(input.getValue().month()).isEqualTo(YearMonth.of(2025, 1));
        assertThat(input.getValue().loadShiftPct()).isEqualByComparingTo("20");
    }

    @Test
    void staffCannotRunTheCustomerSimulation() throws Exception {
        mvc.perform(post("/api/v1/tariffs/simulate").with(staff("BILLING_OFFICER")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"meterId\":\"" + UUID.randomUUID() + "\"}").header("X-Request-Id", "slice-test"))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Access to this resource is denied."))
                .andExpect(jsonPath("$.correlationId").value("slice-test"));
        verifyNoInteractions(tariffs);
    }

    // ----- Helpers -----

    private MockHttpServletRequestBuilder create(String body) {
        return post("/api/v1/ops/tariffs").with(staff("BILLING_OFFICER")).contentType(MediaType.APPLICATION_JSON)
                .content(body).header("X-Request-Id", "slice-test");
    }

    private MockHttpServletRequestBuilder simulate(String body) {
        return post("/api/v1/tariffs/simulate").with(customer()).contentType(MediaType.APPLICATION_JSON).content(body)
                .header("X-Request-Id", "slice-test");
    }

    private static TariffPlan plan(boolean active) {
        return new TariffPlan(UUID.randomUUID(), "DOM-2099", 1, "Domestic 2099", "DOMESTIC", LocalDate.of(2099, 4, 1),
                null, BigDecimal.TEN, new BigDecimal("0.25"), new BigDecimal("16"), ZERO, new BigDecimal("3"),
                SolarPolicy.CARRY_FORWARD, new BigDecimal("0.05"), new BigDecimal("5"), 15, active,
                List.of(new TariffPlan.Slab(ZERO, BigDecimal.valueOf(100), BigDecimal.valueOf(3)),
                        new TariffPlan.Slab(BigDecimal.valueOf(100), null, BigDecimal.valueOf(5))),
                List.of(new TariffPlan.TimeWindow("NORMAL", 0, 24, BigDecimal.ONE)));
    }

    private static JwtRequestPostProcessor customer() {
        return jwt().jwt(token -> token.subject(USER.toString()).claim("role", "CUSTOMER"))
                .authorities(new SimpleGrantedAuthority("ROLE_CUSTOMER"));
    }

    private static JwtRequestPostProcessor staff(String role) {
        return jwt().jwt(token -> token.subject(UUID.randomUUID().toString()).claim("role", role))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }
}
