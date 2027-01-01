package com.powerbill.metering.internal;

import static com.powerbill.metering.MeterUsage.BILLING_ZONE;
import static java.math.BigDecimal.ZERO;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import com.powerbill.audit.AuditAction;
import com.powerbill.common.RequestContext;
import com.powerbill.consumer.MeterDirectory;
import com.powerbill.consumer.MeterDirectory.Meter;
import com.powerbill.metering.AnomalyRegistry.Reason;
import com.powerbill.metering.MeterUsage.Reading;
import com.powerbill.metering.MeteringEvents.AnomalyFlagged;
import com.powerbill.metering.internal.ReadingStore.VeeException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/** Validation, VEE checks, estimation, correction and anomaly review in the metering service, without a database. */
@ExtendWith(MockitoExtension.class)
class MeteringRulesTests {
    /** Midnight on 1 January 2026 in Asia/Kolkata: a whole, past local hour. */
    private static final Instant HOUR = ZonedDateTime.of(2026, 1, 1, 0, 0, 0, 0, BILLING_ZONE).toInstant();
    private static final RequestContext REQUEST = new RequestContext("test", "127.0.0.1", "junit");

    @Mock ReadingStore store;
    @Mock MeterDirectory directory;
    @Mock ApplicationEventPublisher events;

    private final UUID meterId = UUID.randomUUID();
    private final UUID staffId = UUID.randomUUID();
    private Jwt actor;
    private MeteringService metering;

    @BeforeEach
    void setUp() {
        metering = new MeteringService(store, directory, events, JsonMapper.builder().build());
        actor = Jwt.withTokenValue("token").header("alg", "none").subject(staffId.toString())
                .claim("role", "FIELD_ENGINEER").build();
    }

    // ----- Ingest -----

    @Test
    void refusesReadingsForAMeterThatIsNotActive() {
        when(directory.meter(meterId)).thenReturn(meter("SUSPENDED", false));

        assertStatus(() -> ingest(List.of(input(HOUR, "1"))), HttpStatus.CONFLICT, "The meter is not active.");
        verifyNoInteractions(store);
    }

    @Test
    void refusesAnEmptyBatch() {
        when(directory.meter(meterId)).thenReturn(meter("ACTIVE", false));

        assertStatus(() -> ingest(List.of()), HttpStatus.BAD_REQUEST, "Supply between 1 and 2000 hourly readings.");
    }

    @Test
    void refusesABatchOfMoreThanTwoThousandReadings() {
        when(directory.meter(meterId)).thenReturn(meter("ACTIVE", false));

        assertStatus(() -> ingest(Collections.nCopies(2001, input(HOUR, "1"))), HttpStatus.BAD_REQUEST,
                "Supply between 1 and 2000 hourly readings.");
        verifyNoInteractions(store);
    }

    @Test
    void refusesTheSameIntervalTwiceInOneBatch() {
        when(directory.meter(meterId)).thenReturn(meter("ACTIVE", false));

        assertStatus(() -> ingest(List.of(input(HOUR, "1"), input(HOUR, "2"))), HttpStatus.BAD_REQUEST,
                "Each interval can appear only once in a batch.");
        verifyNoInteractions(store);
    }

    @Test
    void requiresATimestampAndBothEnergyValues() {
        when(directory.meter(meterId)).thenReturn(meter("ACTIVE", false));
        String detail = "Supply a timestamp and import and export energy for each reading.";

        assertStatus(() -> ingest(List.of(new MeteringService.Input(null, ZERO, ZERO, null, null))),
                HttpStatus.BAD_REQUEST, detail);
        assertStatus(() -> ingest(List.of(new MeteringService.Input(HOUR, null, ZERO, null, null))),
                HttpStatus.BAD_REQUEST, detail);
        assertStatus(() -> ingest(List.of(new MeteringService.Input(HOUR, ZERO, null, null, null))),
                HttpStatus.BAD_REQUEST, detail);
        verifyNoInteractions(store);
    }

    @Test
    void requiresTimestampsOnAPastWholeLocalHourSince2000() {
        when(directory.meter(meterId)).thenReturn(meter("ACTIVE", false));
        String detail = "Reading timestamps must begin at a past Asia/Kolkata hour.";
        Instant nextHour = ZonedDateTime.now(BILLING_ZONE).truncatedTo(ChronoUnit.HOURS).plusHours(2).toInstant();
        Instant before2000 = ZonedDateTime.of(1999, 12, 31, 23, 0, 0, 0, BILLING_ZONE).toInstant();

        for (Instant start : List.of(HOUR.plusSeconds(60), HOUR.plusSeconds(1), HOUR.plusNanos(1), nextHour,
                before2000)) {
            assertStatus(() -> ingest(List.of(input(start, "1"))), HttpStatus.BAD_REQUEST, detail);
        }
        verifyNoInteractions(store);
    }

    @Test
    void refusesValuesOutsideTheirRangeOrPrecision() {
        when(directory.meter(meterId)).thenReturn(meter("ACTIVE", false));
        String detail = "A reading value is outside its supported range or precision.";
        List<MeteringService.Input> invalid = List.of(
                new MeteringService.Input(HOUR, new BigDecimal("-0.1"), ZERO, null, null),
                new MeteringService.Input(HOUR, new BigDecimal("100000000"), ZERO, null, null),
                new MeteringService.Input(HOUR, new BigDecimal("1.00001"), ZERO, null, null),
                new MeteringService.Input(HOUR, ZERO, new BigDecimal("-1"), null, null),
                new MeteringService.Input(HOUR, ZERO, ZERO, new BigDecimal("10000"), null),
                new MeteringService.Input(HOUR, ZERO, ZERO, new BigDecimal("230.001"), null),
                new MeteringService.Input(HOUR, ZERO, ZERO, null, new BigDecimal("1.01")),
                new MeteringService.Input(HOUR, ZERO, ZERO, null, new BigDecimal("0.9512")));

        for (var reading : invalid) {
            assertStatus(() -> ingest(List.of(reading)), HttpStatus.BAD_REQUEST, detail);
        }
        verifyNoInteractions(store);
    }

    @Test
    void storesAValidReadingSortedByTimeAndCountsDuplicates() {
        when(directory.meter(meterId)).thenReturn(meter("ACTIVE", false));
        when(store.writeAll(eq(meterId), any())).thenReturn(Set.of(HOUR));
        var later = new MeteringService.Input(HOUR.plusSeconds(3600), new BigDecimal("1.25"), ZERO,
                new BigDecimal("230"), new BigDecimal("0.95"));

        var result = ingest(List.of(later, input(HOUR, "2")));

        assertThat(result).isEqualTo(new MeteringService.Ingestion(1, 1, 0));
        ArgumentCaptor<List<Reading>> written = ArgumentCaptor.captor();
        verify(store).writeAll(eq(meterId), written.capture());
        assertThat(written.getValue()).extracting(Reading::start).containsExactly(HOUR, HOUR.plusSeconds(3600));
        assertThat(written.getValue()).extracting(Reading::quality).containsOnly("VALID");
        verify(store, never()).exceptions(any(), any());
        verify(events).publishEvent(any(AuditAction.class));
    }

    @Test
    void marksEstimatedGreenButtonReadingsAsEstimatedButNotOtherSources() {
        when(directory.meter(meterId)).thenReturn(meter("ACTIVE", false));
        storeEveryReadingAsNew();
        var estimated = new MeteringService.Input(HOUR, BigDecimal.ONE, ZERO, null, null, true);

        metering.ingest(meterId, List.of(estimated), "GREEN_BUTTON", actor, REQUEST);
        metering.ingest(meterId, List.of(estimated), "CSV", actor, REQUEST);
        metering.ingest(meterId, List.of(input(HOUR, "1")), "GREEN_BUTTON", actor, REQUEST);

        ArgumentCaptor<List<Reading>> written = ArgumentCaptor.captor();
        verify(store, times(3)).writeAll(eq(meterId), written.capture());
        assertThat(written.getAllValues().stream().flatMap(List::stream)).extracting(Reading::quality)
                .containsExactly("ESTIMATED", "VALID", "VALID");
    }

    @Test
    void allowsExportOnANetMeteredMeterAndVoltageAndPowerFactorInsideTheBand() {
        when(directory.meter(meterId)).thenReturn(meter("ACTIVE", true));
        storeEveryReadingAsNew();

        var result = ingest(List.of(new MeteringService.Input(HOUR, new BigDecimal("7.5"), new BigDecimal("2"),
                new BigDecimal("180"), new BigDecimal("0.70")), new MeteringService.Input(HOUR.plusSeconds(3600),
                ZERO, new BigDecimal("3"), new BigDecimal("270"), BigDecimal.ONE)));

        assertThat(result).isEqualTo(new MeteringService.Ingestion(2, 0, 0));
        verify(store, never()).anomaly(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void flagsEachVeeRuleWithItsOwnAnomalyType() {
        when(directory.meter(meterId)).thenReturn(meter("ACTIVE", false));
        storeEveryReadingAsNew();
        when(store.anomaly(eq(meterId), any(), any(), anyString(), eq("HIGH"), any(), anyString()))
                .thenReturn(Optional.of(UUID.randomUUID()));

        var result = ingest(List.of(
                new MeteringService.Input(HOUR, new BigDecimal("7.6"), ZERO, null, null),
                new MeteringService.Input(HOUR.plusSeconds(3600), ZERO, new BigDecimal("0.5"), null, null),
                new MeteringService.Input(HOUR.plusSeconds(7200), ZERO, ZERO, new BigDecimal("179.99"), null),
                new MeteringService.Input(HOUR.plusSeconds(10800), ZERO, ZERO, new BigDecimal("270.01"), null),
                new MeteringService.Input(HOUR.plusSeconds(14400), ZERO, ZERO, null, new BigDecimal("0.69"))));

        assertThat(result).isEqualTo(new MeteringService.Ingestion(5, 0, 5));
        var types = ArgumentCaptor.forClass(String.class);
        verify(store, times(5)).anomaly(eq(meterId), any(), any(), types.capture(), eq("HIGH"), any(), anyString());
        assertThat(types.getAllValues()).containsExactly("SPIKE", "TAMPER_SUSPECTED", "VOLTAGE_FAULT", "VOLTAGE_FAULT",
                "POWER_FACTOR_DROP");
        verify(store).exceptions(meterId, List.of(new VeeException(HOUR, "ABOVE_SANCTIONED_LOAD"),
                new VeeException(HOUR.plusSeconds(3600), "UNEXPECTED_EXPORT"),
                new VeeException(HOUR.plusSeconds(7200), "VOLTAGE_OUTSIDE_RANGE"),
                new VeeException(HOUR.plusSeconds(10800), "VOLTAGE_OUTSIDE_RANGE"),
                new VeeException(HOUR.plusSeconds(14400), "LOW_POWER_FACTOR")));
        assertThat(published(AnomalyFlagged.class)).extracting(AnomalyFlagged::summary).containsExactly(
                "Hourly import exceeded 1.5x the sanctioned load",
                "Energy export recorded on a meter without net metering",
                "Voltage outside the 180 V to 270 V band", "Voltage outside the 180 V to 270 V band",
                "Power factor fell below 0.70");
        ArgumentCaptor<List<Reading>> written = ArgumentCaptor.captor();
        verify(store).writeAll(eq(meterId), written.capture());
        assertThat(written.getValue()).extracting(Reading::quality).containsOnly("FLAGGED");
    }

    @Test
    void recordsOneExceptionPerFailedRuleButOneAnomalyNamedAfterTheFirst() {
        when(directory.meter(meterId)).thenReturn(meter("ACTIVE", false));
        storeEveryReadingAsNew();
        when(store.anomaly(any(), any(), any(), any(), any(), any(), any())).thenReturn(Optional.empty());

        ingest(List.of(new MeteringService.Input(HOUR, new BigDecimal("8"), BigDecimal.ONE, new BigDecimal("100"),
                new BigDecimal("0.5"))));

        verify(store).exceptions(meterId, List.of(new VeeException(HOUR, "ABOVE_SANCTIONED_LOAD"),
                new VeeException(HOUR, "UNEXPECTED_EXPORT"), new VeeException(HOUR, "VOLTAGE_OUTSIDE_RANGE"),
                new VeeException(HOUR, "LOW_POWER_FACTOR")));
        verify(store).anomaly(eq(meterId), eq(HOUR), eq(HOUR.plusSeconds(3600)), eq("SPIKE"), eq("HIGH"),
                eq(BigDecimal.valueOf(75)), anyString());
        // The store reported an existing anomaly for the window, so only the audit event is published.
        verify(events, never()).publishEvent(any(AnomalyFlagged.class));
    }

    @Test
    void doesNotFlagAnIntervalThatWasAlreadyStored() {
        when(directory.meter(meterId)).thenReturn(meter("ACTIVE", false));
        when(store.writeAll(eq(meterId), any())).thenReturn(Set.of());

        var result = ingest(List.of(new MeteringService.Input(HOUR, new BigDecimal("8"), ZERO, null, null)));

        assertThat(result).isEqualTo(new MeteringService.Ingestion(0, 1, 0));
        verify(store, never()).exceptions(any(), any());
        verify(store, never()).anomaly(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void anAnomalyWithoutReasonsIsSummarizedByItsType() {
        UUID created = UUID.randomUUID();
        when(store.anomaly(meterId, HOUR, HOUR.plusSeconds(86400), "NIGHT_USAGE", "MEDIUM", BigDecimal.TEN, "[]"))
                .thenReturn(Optional.of(created));

        var result = metering.record(meterId, HOUR, HOUR.plusSeconds(86400), "NIGHT_USAGE", "MEDIUM", BigDecimal.TEN,
                List.of(), "ML");

        assertThat(result).contains(created);
        var event = ArgumentCaptor.forClass(AnomalyFlagged.class);
        verify(events).publishEvent(event.capture());
        assertThat(event.getValue().summary()).isEqualTo("NIGHT_USAGE");
        assertThat(event.getValue().source()).isEqualTo("ML");
        assertThat(event.getValue().anomalyId()).isEqualTo(created);
    }

    @Test
    void anAnomalyWithReasonsIsSummarizedByTheFirstReason() {
        when(store.anomaly(eq(meterId), any(), any(), any(), any(), any(), anyString()))
                .thenReturn(Optional.of(UUID.randomUUID()));

        metering.record(meterId, HOUR, HOUR.plusSeconds(3600), "ZERO_READS", "LOW", BigDecimal.ONE,
                List.of(new Reason("FLATLINE", "No consumption for 48 hours"), new Reason("OTHER", "Second")), "ML");

        var event = ArgumentCaptor.forClass(AnomalyFlagged.class);
        verify(events).publishEvent(event.capture());
        assertThat(event.getValue().summary()).isEqualTo("No consumption for 48 hours");
    }

    private void storeEveryReadingAsNew() {
        when(store.writeAll(eq(meterId), any())).thenAnswer(call -> call.<List<Reading>>getArgument(1).stream()
                .map(Reading::start).collect(Collectors.toSet()));
    }

    // ----- Staff interval view -----

    @Test
    void staffIntervalsNeedAnIncreasingWindowOfAtMostSevenDays() {
        String detail = "Choose a window of up to seven days.";

        assertStatus(() -> metering.staffIntervals(meterId, HOUR, HOUR), HttpStatus.BAD_REQUEST, detail);
        assertStatus(() -> metering.staffIntervals(meterId, HOUR, HOUR.minusSeconds(3600)), HttpStatus.BAD_REQUEST,
                detail);
        assertStatus(() -> metering.staffIntervals(meterId, HOUR, HOUR.plus(Duration.ofDays(7)).plusSeconds(3600)),
                HttpStatus.BAD_REQUEST, detail);
        verifyNoInteractions(directory, store);
    }

    @Test
    void staffIntervalsListTheMissingPastHoursAndCountFlaggedReadings() {
        Instant to = HOUR.plus(Duration.ofHours(4));
        when(directory.meter(meterId)).thenReturn(meter("ACTIVE", false));
        when(store.readings(meterId, HOUR.plusSeconds(600), to)).thenReturn(List.of(
                reading(HOUR.plusSeconds(3600), "VALID"), reading(HOUR.plusSeconds(7200), "FLAGGED")));

        // The window starts ten minutes into an IST hour, so the first hour still counts.
        var result = metering.staffIntervals(meterId, HOUR.plusSeconds(600), to);

        assertThat(result.meterId()).isEqualTo(meterId);
        assertThat(result.meterSerial()).isEqualTo("M-TEST-01");
        assertThat(result.flaggedCount()).isEqualTo(1);
        assertThat(result.missing()).containsExactly(HOUR, HOUR.plusSeconds(10800));
    }

    @Test
    void staffIntervalsDoNotReportFutureHoursAsMissing() {
        Instant thisHour = ZonedDateTime.now(BILLING_ZONE).truncatedTo(ChronoUnit.HOURS).toInstant();
        Instant from = thisHour.minus(Duration.ofHours(2));
        Instant to = thisHour.plus(Duration.ofHours(4));
        when(directory.meter(meterId)).thenReturn(meter("ACTIVE", false));
        when(store.readings(meterId, from, to)).thenReturn(List.of());

        var result = metering.staffIntervals(meterId, from, to);

        // Hours two and three hours ahead stay in the future even if the clock passes the hour during the test.
        assertThat(result.missing()).contains(from, from.plusSeconds(3600))
                .allSatisfy(hour -> assertThat(hour).isBefore(Instant.now()));
        assertThat(result.missing()).doesNotContain(thisHour.plus(Duration.ofHours(2)),
                thisHour.plus(Duration.ofHours(3)));
    }

    // ----- Estimation -----

    @Test
    void estimationNeedsTheStartOfTheMissingHour() {
        assertStatus(() -> metering.estimate(meterId, null, actor, REQUEST), HttpStatus.BAD_REQUEST,
                "Specify the start of the missing hour.");
        verifyNoInteractions(directory, store);
    }

    @Test
    void estimationRefusesAStartThatIsNotAWholeHour() {
        when(directory.meter(meterId)).thenReturn(meter("ACTIVE", false));

        assertStatus(() -> metering.estimate(meterId, HOUR.plusSeconds(1800), actor, REQUEST), HttpStatus.BAD_REQUEST,
                "Reading timestamps must begin at a past Asia/Kolkata hour.");
        verifyNoInteractions(store);
    }

    @Test
    void estimatesImportOnlyForAMeterWithoutNetMetering() {
        when(directory.meter(meterId)).thenReturn(meter("ACTIVE", false));
        when(store.historicalMean(meterId, HOUR, false)).thenReturn(new BigDecimal("1.2345"));
        when(store.write(eq(meterId), any())).thenReturn(1);

        var result = metering.estimate(meterId, HOUR, actor, REQUEST);

        assertThat(result).isEqualTo(new Reading(HOUR, new BigDecimal("1.2345"), ZERO, null, null, "MANUAL",
                "ESTIMATED"));
        verify(store, never()).historicalMean(meterId, HOUR, true);
        var audit = ArgumentCaptor.forClass(AuditAction.class);
        verify(events).publishEvent(audit.capture());
        assertThat(audit.getValue().action()).isEqualTo("METER_READING_ESTIMATED");
        assertThat(audit.getValue().actorId()).isEqualTo(staffId);
        assertThat(audit.getValue().actorRole()).isEqualTo("FIELD_ENGINEER");
    }

    @Test
    void estimatesExportFromHistoryForANetMeteredMeter() {
        when(directory.meter(meterId)).thenReturn(meter("ACTIVE", true));
        when(store.historicalMean(meterId, HOUR, false)).thenReturn(new BigDecimal("0.5"));
        when(store.historicalMean(meterId, HOUR, true)).thenReturn(new BigDecimal("2.25"));
        when(store.write(eq(meterId), any())).thenReturn(1);

        var result = metering.estimate(meterId, HOUR, actor, REQUEST);

        assertThat(result.exportKwh()).isEqualByComparingTo("2.25");
        assertThat(result.importKwh()).isEqualByComparingTo("0.5");
    }

    @Test
    void estimationNeedsEnoughHistoryForEachChannel() {
        String detail = "At least three valid readings from the same hour in the past seven days are required.";
        when(directory.meter(meterId)).thenReturn(meter("ACTIVE", false));
        when(store.historicalMean(meterId, HOUR, false)).thenReturn(null);

        assertStatus(() -> metering.estimate(meterId, HOUR, actor, REQUEST), HttpStatus.CONFLICT, detail);

        when(directory.meter(meterId)).thenReturn(meter("ACTIVE", true));
        when(store.historicalMean(meterId, HOUR, false)).thenReturn(BigDecimal.ONE);
        when(store.historicalMean(meterId, HOUR, true)).thenReturn(null);

        assertStatus(() -> metering.estimate(meterId, HOUR, actor, REQUEST), HttpStatus.CONFLICT, detail);
        verify(store, never()).write(any(), any());
    }

    @Test
    void estimationRefusesAnHourThatAlreadyHasAReading() {
        when(directory.meter(meterId)).thenReturn(meter("ACTIVE", false));
        when(store.historicalMean(meterId, HOUR, false)).thenReturn(BigDecimal.ONE);
        when(store.write(eq(meterId), any())).thenReturn(0);

        assertStatus(() -> metering.estimate(meterId, HOUR, actor, REQUEST), HttpStatus.CONFLICT,
                "A reading already exists for this hour.");
        verifyNoInteractions(events);
    }

    // ----- Correction -----

    @Test
    void correctionNeedsAReadingAndAShortReason() {
        String detail = "Supply the revised reading and a short reason.";
        var revised = input(HOUR, "1");

        assertStatus(() -> metering.correct(meterId, null, "Meter swap", actor, REQUEST), HttpStatus.BAD_REQUEST,
                detail);
        assertStatus(() -> metering.correct(meterId, revised, null, actor, REQUEST), HttpStatus.BAD_REQUEST, detail);
        assertStatus(() -> metering.correct(meterId, revised, "   ", actor, REQUEST), HttpStatus.BAD_REQUEST, detail);
        assertStatus(() -> metering.correct(meterId, revised, "x".repeat(501), actor, REQUEST),
                HttpStatus.BAD_REQUEST, detail);
        verifyNoInteractions(directory, store);
    }

    @Test
    void correctionRefusesAReadingThatStillFailsTheVeeRules() {
        when(directory.meter(meterId)).thenReturn(meter("ACTIVE", false));

        assertStatus(() -> metering.correct(meterId, new MeteringService.Input(HOUR, ZERO, ZERO, new BigDecimal("150"),
                null), "Voltage was misread", actor, REQUEST), HttpStatus.BAD_REQUEST,
                "The revised reading still fails data quality checks.");
        verifyNoInteractions(store);
    }

    @Test
    void correctionAnswers404WhenTheHourHasNoReading() {
        when(directory.meter(meterId)).thenReturn(meter("ACTIVE", false));
        when(store.readings(meterId, HOUR, HOUR.plusSeconds(3600))).thenReturn(List.of());

        assertStatus(() -> metering.correct(meterId, input(HOUR, "1"), "Field visit", actor, REQUEST),
                HttpStatus.NOT_FOUND, "Reading was not found.");
        verify(store, never()).correct(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void correctionReplacesTheFlaggedReadingWithAValidManualOne() {
        var old = new Reading(HOUR, new BigDecimal("9"), ZERO, new BigDecimal("150"), null, "AMI_STREAM", "FLAGGED");
        when(directory.meter(meterId)).thenReturn(meter("ACTIVE", false));
        when(store.readings(meterId, HOUR, HOUR.plusSeconds(3600))).thenReturn(List.of(old));
        var revised = new MeteringService.Input(HOUR, new BigDecimal("1.5"), ZERO, new BigDecimal("231"),
                new BigDecimal("0.92"));

        var result = metering.correct(meterId, revised, "  Field visit confirmed a stuck register  ", actor, REQUEST);

        assertThat(result).isEqualTo(new Reading(HOUR, new BigDecimal("1.5"), ZERO, new BigDecimal("231"),
                new BigDecimal("0.92"), "MANUAL", "VALID"));
        var previous = ArgumentCaptor.forClass(String.class);
        var replacement = ArgumentCaptor.forClass(String.class);
        verify(store).correct(eq(meterId), eq(old), eq(result), eq(staffId),
                eq("Field visit confirmed a stuck register"), previous.capture(), replacement.capture());
        assertThat(previous.getValue()).contains("\"quality\":\"FLAGGED\"");
        assertThat(replacement.getValue()).contains("\"source\":\"MANUAL\"");
        var audit = ArgumentCaptor.forClass(AuditAction.class);
        verify(events).publishEvent(audit.capture());
        assertThat(audit.getValue().action()).isEqualTo("METER_READING_CORRECTED");
    }

    // ----- Anomaly review -----

    @ParameterizedTest
    @ValueSource(strings = {"OPEN", "CLOSED", "confirmed_fault"})
    void anomalyReviewRefusesAnOpenOrUnknownOutcome(String status) {
        assertStatus(() -> metering.resolve(UUID.randomUUID(), status, null, actor, REQUEST), HttpStatus.BAD_REQUEST,
                "Select an investigation outcome and use at most 1000 characters in the notes.");
        verifyNoInteractions(store, events);
    }

    @Test
    void anomalyReviewLimitsTheNotesToOneThousandCharacters() {
        assertStatus(() -> metering.resolve(UUID.randomUUID(), "FALSE_POSITIVE", "n".repeat(1001), actor, REQUEST),
                HttpStatus.BAD_REQUEST, "Select an investigation outcome and use at most 1000 characters in the notes.");
        verifyNoInteractions(store, events);
    }

    @Test
    void anomalyReviewRecordsTheOutcomeAndTheReviewer() {
        UUID id = UUID.randomUUID();
        var resolved = anomaly(id, "CONFIRMED_TAMPER");
        when(store.resolve(id, staffId, "CONFIRMED_TAMPER", "n".repeat(1000))).thenReturn(resolved);
        when(store.resolve(id, staffId, "INVESTIGATING", null)).thenReturn(anomaly(id, "INVESTIGATING"));

        assertThat(metering.resolve(id, "CONFIRMED_TAMPER", "n".repeat(1000), actor, REQUEST)).isEqualTo(resolved);
        assertThat(metering.resolve(id, "INVESTIGATING", null, actor, REQUEST).status()).isEqualTo("INVESTIGATING");

        var audit = ArgumentCaptor.forClass(AuditAction.class);
        verify(events, times(2)).publishEvent(audit.capture());
        assertThat(audit.getAllValues()).extracting(AuditAction::action).containsOnly("METER_ANOMALY_UPDATED");
        assertThat(audit.getAllValues()).extracting(AuditAction::entityType).containsOnly("METER_ANOMALY");
    }

    // ----- Helpers -----

    private MeteringService.Ingestion ingest(List<MeteringService.Input> batch) {
        return metering.ingest(meterId, batch, "AMI_STREAM", actor, REQUEST);
    }

    /** Events of one type published so far, in order. */
    private <T> List<T> published(Class<T> type) {
        return Mockito.mockingDetails(events).getInvocations().stream()
                .map(invocation -> (Object) invocation.getArgument(0)).filter(type::isInstance).map(type::cast)
                .toList();
    }

    private static void assertStatus(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, HttpStatus status,
            String detail) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ResponseStatusException.class, error -> {
            assertThat(error.getStatusCode()).isEqualTo(status);
            assertThat(error.getReason()).isEqualTo(detail);
        });
    }

    private static MeteringService.Input input(Instant start, String importKwh) {
        return new MeteringService.Input(start, new BigDecimal(importKwh), ZERO, null, null);
    }

    private static Reading reading(Instant start, String quality) {
        return new Reading(start, BigDecimal.ONE, ZERO, null, null, "AMI_STREAM", quality);
    }

    /** A 5 kW meter, so imports above 7.5 kWh in an hour fail the sanctioned load rule. */
    private Meter meter(String status, boolean netMetering) {
        return new Meter(meterId, UUID.randomUUID(), "M-TEST-01", "DOMESTIC", new BigDecimal("5"), netMetering,
                netMetering ? new BigDecimal("3") : null, null, status, OffsetDateTime.parse("2024-01-01T00:00:00Z"),
                1);
    }

    private ReadingStore.Anomaly anomaly(UUID id, String status) {
        var window = OffsetDateTime.parse("2026-01-01T00:00:00+05:30");
        return new ReadingStore.Anomaly(id, meterId, "M-TEST-01", window, window.plusHours(1), "SPIKE", "HIGH",
                BigDecimal.valueOf(75), status, null, "[]", window);
    }
}
