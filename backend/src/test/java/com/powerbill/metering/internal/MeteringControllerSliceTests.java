package com.powerbill.metering.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import com.powerbill.common.WebSliceSupport;
import com.powerbill.consumer.MeterDirectory;
import com.powerbill.metering.MeterUsage.Reading;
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
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.server.ResponseStatusException;

/**
 * Request parsing, staff-only access and RFC 7807 problem bodies for the metering endpoints. The customer readings
 * list is left to the paging work and is not covered here.
 */
@WebMvcTest(MeteringController.class)
@Import(WebSliceSupport.class)
class MeteringControllerSliceTests {
    private static final String CSV_HEADER = "start,import_kwh,export_kwh,voltage,power_factor";
    private static final Instant HOUR = Instant.parse("2025-12-31T18:30:00Z");
    private static final UUID METER = UUID.randomUUID();

    @Autowired MockMvc mvc;
    @MockitoBean MeteringService metering;
    @MockitoBean GreenButton greenButton;
    @MockitoBean AmiSimulator simulator;

    // ----- Posting readings -----

    @Test
    void ingestRejectsABatchOfMoreThanTwoThousandReadings() throws Exception {
        String batch = "[" + "{},".repeat(2000) + "{}]";

        problem(mvc.perform(readings(batch)), 400, "A batch can contain at most 2000 readings.");
        verifyNoInteractions(metering);
    }

    @Test
    void ingestRejectsAnArrayItemThatIsNotAnObject() throws Exception {
        problem(mvc.perform(readings("[1]")), 400, "A reading must be a JSON object.");
        verifyNoInteractions(metering);
    }

    @Test
    void ingestRejectsAReadingWithAnUnreadableTimestamp() throws Exception {
        problem(mvc.perform(readings("{\"start\":\"yesterday\",\"importKwh\":1,\"exportKwh\":0}")), 400,
                "Supply one reading or an array of hourly readings.");
        verifyNoInteractions(metering);
    }

    @Test
    void ingestRejectsABodyThatIsNotJson() throws Exception {
        mvc.perform(readings("start=now"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.correlationId").value("slice-test"));
        verifyNoInteractions(metering);
    }

    @Test
    void ingestPassesASingleReadingAsAStreamBatch() throws Exception {
        when(metering.ingest(eq(METER), anyList(), eq("AMI_STREAM"), any(), any()))
                .thenReturn(new MeteringService.Ingestion(1, 0, 0));

        mvc.perform(readings("{\"start\":\"" + HOUR + "\",\"importKwh\":1.25,\"exportKwh\":0,\"voltage\":231}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.inserted").value(1))
                .andExpect(jsonPath("$.duplicates").value(0))
                .andExpect(jsonPath("$.flagged").value(0));

        var batch = ingested("AMI_STREAM");
        assertThat(batch).singleElement().satisfies(input -> {
            assertThat(input.start()).isEqualTo(HOUR);
            assertThat(input.importKwh()).isEqualByComparingTo("1.25");
            assertThat(input.voltage()).isEqualByComparingTo("231");
            assertThat(input.powerFactor()).isNull();
            assertThat(input.estimated()).isFalse();
        });
    }

    @Test
    void ingestPassesAnArrayOfReadingsInOrder() throws Exception {
        when(metering.ingest(eq(METER), anyList(), eq("AMI_STREAM"), any(), any()))
                .thenReturn(new MeteringService.Ingestion(1, 1, 1));
        String later = HOUR.plusSeconds(3600).toString();

        mvc.perform(readings("[{\"start\":\"" + HOUR + "\",\"importKwh\":1,\"exportKwh\":0},"
                        + "{\"start\":\"" + later + "\",\"importKwh\":2,\"exportKwh\":0.5}]"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.flagged").value(1));

        assertThat(ingested("AMI_STREAM")).extracting(MeteringService.Input::start)
                .containsExactly(HOUR, HOUR.plusSeconds(3600));
    }

    @Test
    void customersCannotPostReadings() throws Exception {
        mvc.perform(post("/api/v1/meters/" + METER + "/readings").with(customer())
                        .contentType(MediaType.APPLICATION_JSON).content("{}").header("X-Request-Id", "slice-test"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("Access to this resource is denied."))
                .andExpect(jsonPath("$.correlationId").value("slice-test"));
        verifyNoInteractions(metering);
    }

    // ----- CSV import -----

    @Test
    void csvImportRejectsAnUploadOverTheLimit() throws Exception {
        problem(mvc.perform(csv(CSV_HEADER + "\n" + "x".repeat(500_000))), 400, "The CSV exceeds the upload limit.");
        verifyNoInteractions(metering);
    }

    @Test
    void csvImportNeedsTheHeaderAndBetweenOneAndTwoThousandRecords() throws Exception {
        String detail = "Use the GridIQ CSV header and at most 2000 hourly records.";

        problem(mvc.perform(csv(CSV_HEADER)), 400, detail);
        problem(mvc.perform(csv("start,import,export\n" + HOUR + ",1,0")), 400, detail);
        problem(mvc.perform(csv(CSV_HEADER + "\n" + "row\n".repeat(2001))), 400, detail);
        verifyNoInteractions(metering);
    }

    @Test
    void csvImportNeedsFiveFieldsInEveryRow() throws Exception {
        problem(mvc.perform(csv(CSV_HEADER + "\n" + HOUR + ",1,0,230\n")), 400, "CSV rows must contain five fields.");
        verifyNoInteractions(metering);
    }

    @Test
    void csvImportRejectsAnInvalidTimestampOrNumber() throws Exception {
        String detail = "The CSV contains an invalid timestamp or number.";

        problem(mvc.perform(csv(CSV_HEADER + "\n2026-01-01 00:00,1,0,,")), 400, detail);
        problem(mvc.perform(csv(CSV_HEADER + "\n" + HOUR + ",one,0,,")), 400, detail);
        verifyNoInteractions(metering);
    }

    @Test
    void csvImportReadsBlankVoltageAndPowerFactorAsMissing() throws Exception {
        when(metering.ingest(eq(METER), anyList(), eq("CSV"), any(), any()))
                .thenReturn(new MeteringService.Ingestion(2, 0, 0));

        mvc.perform(csv(CSV_HEADER + "\r\n" + HOUR + ",1.5,0,,\r\n" + HOUR.plusSeconds(3600) + ",1,0.2,230,0.95"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.inserted").value(2));

        var batch = ingested("CSV");
        assertThat(batch).hasSize(2);
        assertThat(batch.get(0).voltage()).isNull();
        assertThat(batch.get(0).powerFactor()).isNull();
        assertThat(batch.get(1).voltage()).isEqualByComparingTo("230");
        assertThat(batch.get(1).powerFactor()).isEqualByComparingTo("0.95");
        assertThat(batch.get(1).exportKwh()).isEqualByComparingTo("0.2");
    }

    // ----- Green Button import, estimation and correction -----

    @Test
    void greenButtonImportIngestsTheParsedFeed() throws Exception {
        var parsed = List.of(new MeteringService.Input(HOUR, BigDecimal.ONE, BigDecimal.ZERO, null, null, true));
        when(greenButton.parse("<feed/>")).thenReturn(parsed);
        when(metering.ingest(eq(METER), eq(parsed), eq("GREEN_BUTTON"), any(), any()))
                .thenReturn(new MeteringService.Ingestion(1, 0, 0));

        mvc.perform(post("/api/v1/meters/" + METER + "/import/green-button").with(staff("FIELD_ENGINEER"))
                        .contentType("application/atom+xml").content("<feed/>"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.inserted").value(1));
    }

    @Test
    void estimationPassesTheRequestedHour() throws Exception {
        when(metering.estimate(eq(METER), eq(HOUR), any(), any())).thenReturn(new Reading(HOUR,
                new BigDecimal("1.1"), BigDecimal.ZERO, null, null, "MANUAL", "ESTIMATED"));

        mvc.perform(post("/api/v1/meters/" + METER + "/readings/estimate").with(staff("BILLING_OFFICER"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"start\":\"" + HOUR + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.quality").value("ESTIMATED"))
                .andExpect(jsonPath("$.voltage").value(nullValue()));
    }

    @Test
    void estimationPassesTheServiceConflictAsAProblem() throws Exception {
        when(metering.estimate(eq(METER), eq(HOUR), any(), any())).thenThrow(
                new ResponseStatusException(HttpStatus.CONFLICT, "A reading already exists for this hour."));

        problem(mvc.perform(post("/api/v1/meters/" + METER + "/readings/estimate").with(staff("SUPER_ADMIN"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"start\":\"" + HOUR + "\"}")
                .header("X-Request-Id", "slice-test")), 409, "A reading already exists for this hour.");
    }

    @Test
    void correctionPassesTheRevisedReadingAndReason() throws Exception {
        when(metering.correct(eq(METER), any(), eq("Field visit"), any(), any())).thenReturn(new Reading(HOUR,
                new BigDecimal("2"), BigDecimal.ZERO, null, null, "MANUAL", "VALID"));

        mvc.perform(patch("/api/v1/meters/" + METER + "/readings").with(staff("FIELD_ENGINEER"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reading\":{\"start\":\"" + HOUR
                                + "\",\"importKwh\":2,\"exportKwh\":0},\"reason\":\"Field visit\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("MANUAL"));

        var revised = ArgumentCaptor.forClass(MeteringService.Input.class);
        verify(metering).correct(eq(METER), revised.capture(), eq("Field visit"), any(), any());
        assertThat(revised.getValue().importKwh()).isEqualByComparingTo("2");
    }

    // ----- Staff tools -----

    @Test
    void meterSearchNeedsTwoToFortyCharacters() throws Exception {
        String detail = "Type at least two characters of a meter serial.";

        problem(mvc.perform(get("/api/v1/ops/metering/meters").param("q", " a ").with(staff("FIELD_ENGINEER"))
                .header("X-Request-Id", "slice-test")), 400, detail);
        problem(mvc.perform(get("/api/v1/ops/metering/meters").with(staff("FIELD_ENGINEER"))
                .header("X-Request-Id", "slice-test")), 400, detail);
        problem(mvc.perform(get("/api/v1/ops/metering/meters").param("q", "M".repeat(41)).with(staff("FIELD_ENGINEER"))
                .header("X-Request-Id", "slice-test")), 400, detail);
        verifyNoInteractions(metering);
    }

    @Test
    void meterSearchStripsTheTextAndAsksForTwentyMeters() throws Exception {
        UUID id = UUID.randomUUID();
        when(metering.searchMeters("M-DEMO", 20)).thenReturn(List.of(new MeterDirectory.Meter(id, UUID.randomUUID(),
                "M-DEMO-01-1", "DOMESTIC", new BigDecimal("5"), false, null, null, "ACTIVE",
                OffsetDateTime.parse("2024-01-01T00:00:00Z"), 1)));

        mvc.perform(get("/api/v1/ops/metering/meters").param("q", "  M-DEMO ").with(staff("BILLING_OFFICER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].meterSerial").value("M-DEMO-01-1"))
                .andExpect(jsonPath("$[0].id").value(id.toString()));
    }

    @Test
    void customersCannotSearchMeters() throws Exception {
        mvc.perform(get("/api/v1/ops/metering/meters").param("q", "M-DEMO").with(customer()))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Access to this resource is denied."))
                .andExpect(jsonPath("$.instance").value("/api/v1/ops/metering/meters"));
        verifyNoInteractions(metering);
    }

    @Test
    void anonymousCallersGetA401Problem() throws Exception {
        mvc.perform(get("/api/v1/ops/metering/meters").param("q", "M-DEMO"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Authentication is required for this resource."));
    }

    @Test
    void intervalsPassTheWindowAsInstants() throws Exception {
        Instant to = HOUR.plusSeconds(7200);
        when(metering.staffIntervals(METER, HOUR, to)).thenReturn(new MeteringService.Intervals(METER, "M-DEMO-03-1",
                List.of(), List.of(HOUR, HOUR.plusSeconds(3600)), 0));

        mvc.perform(get("/api/v1/ops/metering/meters/" + METER + "/intervals")
                        .param("from", "2026-01-01T00:00:00+05:30").param("to", "2026-01-01T02:00:00+05:30")
                        .with(staff("FIELD_ENGINEER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.meterSerial").value("M-DEMO-03-1"))
                .andExpect(jsonPath("$.missing.length()").value(2));
    }

    @Test
    void simulationNeedsADemoMeterAndOneToTwelveMonths() throws Exception {
        String detail = "Select a demo meter and 1 to 12 months.";

        problem(mvc.perform(simulate("{\"months\":3}")), 400, detail);
        problem(mvc.perform(simulate("{\"meterId\":\"" + METER + "\",\"months\":0}")), 400, detail);
        problem(mvc.perform(simulate("{\"meterId\":\"" + METER + "\",\"months\":13}")), 400, detail);
        verifyNoInteractions(simulator);
    }

    @Test
    void simulationReportsTheInsertedHours() throws Exception {
        when(simulator.simulate(METER, 12)).thenReturn(8760);

        mvc.perform(simulate("{\"meterId\":\"" + METER + "\",\"months\":12}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.inserted").value(8760));
    }

    @Test
    void anomalyReviewNeedsAStatus() throws Exception {
        problem(mvc.perform(review("{\"notes\":\"Checked on site\"}")), 400, "Select an investigation status.");
        verifyNoInteractions(metering);
    }

    @Test
    void anomalyReviewPassesTheOutcomeAndNotes() throws Exception {
        var window = OffsetDateTime.parse("2026-01-01T00:00:00+05:30");
        when(metering.resolve(any(), eq("FALSE_POSITIVE"), eq("Checked on site"), any(), any()))
                .thenReturn(new ReadingStore.Anomaly(UUID.randomUUID(), METER, "M-DEMO-04-1", window,
                        window.plusHours(1), "SPIKE", "HIGH", BigDecimal.valueOf(75), "FALSE_POSITIVE",
                        "Checked on site", "[]", window));

        mvc.perform(review("{\"status\":\"FALSE_POSITIVE\",\"notes\":\"Checked on site\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FALSE_POSITIVE"))
                .andExpect(jsonPath("$.meterSerial").value("M-DEMO-04-1"));
    }

    @Test
    void supportAgentsCannotReviewAnomalies() throws Exception {
        mvc.perform(patch("/api/v1/ops/anomalies/" + UUID.randomUUID()).with(staff("SUPPORT_AGENT"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"FALSE_POSITIVE\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("Access to this resource is denied."));
        verifyNoInteractions(metering);
    }

    // ----- Helpers -----

    private static void problem(ResultActions result, int status, String detail) throws Exception {
        result.andExpect(status().is(status))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(status))
                .andExpect(jsonPath("$.detail").value(detail))
                .andExpect(jsonPath("$.correlationId").value("slice-test"));
    }

    @SuppressWarnings("unchecked")
    private List<MeteringService.Input> ingested(String source) {
        ArgumentCaptor<List<MeteringService.Input>> batch = ArgumentCaptor.forClass(List.class);
        verify(metering).ingest(eq(METER), batch.capture(), eq(source), any(), any());
        return batch.getValue();
    }

    private MockHttpServletRequestBuilder readings(String body) {
        return post("/api/v1/meters/" + METER + "/readings").with(staff("FIELD_ENGINEER"))
                .contentType(MediaType.APPLICATION_JSON).content(body).header("X-Request-Id", "slice-test");
    }

    private MockHttpServletRequestBuilder csv(String body) {
        return post("/api/v1/meters/" + METER + "/import/csv").with(staff("BILLING_OFFICER"))
                .contentType("text/csv").content(body).header("X-Request-Id", "slice-test");
    }

    private MockHttpServletRequestBuilder simulate(String body) {
        return post("/api/v1/ops/metering/simulate").with(staff("SUPER_ADMIN"))
                .contentType(MediaType.APPLICATION_JSON).content(body).header("X-Request-Id", "slice-test");
    }

    private MockHttpServletRequestBuilder review(String body) {
        return patch("/api/v1/ops/anomalies/" + UUID.randomUUID()).with(staff("FIELD_ENGINEER"))
                .contentType(MediaType.APPLICATION_JSON).content(body).header("X-Request-Id", "slice-test");
    }

    private static JwtRequestPostProcessor customer() {
        return jwt().jwt(token -> token.subject(UUID.randomUUID().toString()).claim("role", "CUSTOMER"))
                .authorities(new SimpleGrantedAuthority("ROLE_CUSTOMER"));
    }

    private static JwtRequestPostProcessor staff(String role) {
        return jwt().jwt(token -> token.subject(UUID.randomUUID().toString()).claim("role", role))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }
}
