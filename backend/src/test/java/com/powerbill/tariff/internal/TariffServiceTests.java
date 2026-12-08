package com.powerbill.tariff.internal;

import static java.math.BigDecimal.ZERO;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.powerbill.audit.AuditAction;
import com.powerbill.common.RequestContext;
import com.powerbill.consumer.MeterDirectory;
import com.powerbill.consumer.MeterDirectory.Meter;
import com.powerbill.metering.MeterUsage;
import com.powerbill.metering.MeterUsage.Reading;
import com.powerbill.tariff.TariffPlan;
import com.powerbill.tariff.TariffPlan.SolarPolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.server.ResponseStatusException;

/** Draft validation, publishing rules, meter overrides and the what-if simulation in the tariff service. */
@ExtendWith(MockitoExtension.class)
class TariffServiceTests {
    private static final RequestContext REQUEST = new RequestContext("test", "127.0.0.1", "junit");
    private static final LocalDate FAR_FUTURE = LocalDate.of(2099, 4, 1);
    private static final YearMonth JANUARY_2025 = YearMonth.of(2025, 1);

    @Mock TariffStore store;
    @Mock MeterDirectory meters;
    @Mock MeterUsage usage;
    @Mock ApplicationEventPublisher events;

    private final UUID officer = UUID.randomUUID();
    private Jwt actor;
    private TariffService tariffs;

    @BeforeEach
    void setUp() {
        tariffs = new TariffService(store, new TariffCalculator(), meters, usage, events);
        actor = Jwt.withTokenValue("token").header("alg", "none").subject(officer.toString())
                .claim("role", "BILLING_OFFICER").build();
    }

    // ----- Creating drafts -----

    @Test
    void createsADraftWithTheNextVersionAndAuditsIt() {
        when(store.categoryOf("DOM-2099")).thenReturn(Optional.of("DOMESTIC"));
        when(store.nextVersion("DOM-2099")).thenReturn(3);

        var draft = tariffs.create(draft(FAR_FUTURE, null, openSlabs(), fullDay()), actor, REQUEST);

        assertThat(draft.version()).isEqualTo(3);
        assertThat(draft.active()).isFalse();
        assertThat(draft.name()).isEqualTo("Domestic 2099");
        verify(store).lock("code:DOM-2099");
        verify(store).lock("DOMESTIC");
        verify(store).insert(draft, officer);
        var audit = ArgumentCaptor.forClass(AuditAction.class);
        verify(events).publishEvent(audit.capture());
        assertThat(audit.getValue().action()).isEqualTo("TARIFF_VERSION_CREATED");
        assertThat(audit.getValue().changes()).containsEntry("version", 3).containsEntry("code", "DOM-2099");
    }

    @Test
    void createKeepsATariffCodeInItsConnectionCategory() {
        when(store.categoryOf("DOM-2099")).thenReturn(Optional.of("COMMERCIAL"));

        assertStatus(() -> tariffs.create(draft(FAR_FUTURE, null, openSlabs(), fullDay()), actor, REQUEST),
                HttpStatus.CONFLICT, "A tariff code must stay in the same connection category.");
        verify(store, never()).insert(any(), any());
    }

    @Test
    void acceptsAnEndDateAfterTheStartDate() {
        when(store.categoryOf("DOM-2099")).thenReturn(Optional.empty());
        when(store.nextVersion("DOM-2099")).thenReturn(1);

        var draft = tariffs.create(draft(FAR_FUTURE, FAR_FUTURE.plusDays(1), openSlabs(), fullDay()), actor, REQUEST);

        assertThat(draft.effectiveTo()).isEqualTo(FAR_FUTURE.plusDays(1));
    }

    @Test
    void refusesAnEndDateThatIsNotAfterTheStartDate() {
        when(store.categoryOf("DOM-2099")).thenReturn(Optional.empty());
        when(store.nextVersion("DOM-2099")).thenReturn(1);

        assertInvalid(draft(FAR_FUTURE, FAR_FUTURE, openSlabs(), fullDay()),
                "The exclusive end date must be after the start date.");
        assertInvalid(draft(FAR_FUTURE, FAR_FUTURE.minusDays(1), openSlabs(), fullDay()),
                "The exclusive end date must be after the start date.");
    }

    @Test
    void refusesSlabsThatAreNotContiguousFromZero() {
        when(store.categoryOf("DOM-2099")).thenReturn(Optional.empty());
        when(store.nextVersion("DOM-2099")).thenReturn(1);
        String detail = "Slabs must be contiguous, ordered, and start at zero.";

        assertInvalid(draft(FAR_FUTURE, null, List.of(slab("10", null)), fullDay()), detail);
        assertInvalid(draft(FAR_FUTURE, null, List.of(slab("0", "100"), slab("150", null)), fullDay()), detail);
        assertInvalid(draft(FAR_FUTURE, null, List.of(slab("0", "0"), slab("0", null)), fullDay()), detail);
        assertInvalid(draft(FAR_FUTURE, null, List.of(slab("0", null), slab("100", null)), fullDay()), detail);
    }

    @Test
    void refusesAClosedLastSlab() {
        when(store.categoryOf("DOM-2099")).thenReturn(Optional.empty());
        when(store.nextVersion("DOM-2099")).thenReturn(1);

        assertInvalid(draft(FAR_FUTURE, null, List.of(slab("0", "100"), slab("100", "300")), fullDay()),
                "The last slab must have an open upper boundary.");
    }

    @Test
    void refusesTimeWindowsThatOverlapLeaveGapsOrMissHours() {
        when(store.categoryOf("DOM-2099")).thenReturn(Optional.empty());
        when(store.nextVersion("DOM-2099")).thenReturn(1);
        String ordered = "Time windows must be ordered and contiguous without overlap.";

        assertInvalid(draft(FAR_FUTURE, null, openSlabs(), List.of(window("NORMAL", 1, 24))), ordered);
        assertInvalid(draft(FAR_FUTURE, null, openSlabs(), List.of(window("NORMAL", 0, 10),
                window("EVENING_PEAK", 9, 24))), ordered);
        assertInvalid(draft(FAR_FUTURE, null, openSlabs(), List.of(window("NORMAL", 0, 0),
                window("NORMAL", 0, 24))), ordered);
        assertInvalid(draft(FAR_FUTURE, null, openSlabs(), List.of(window("NORMAL", 0, 18),
                window("EVENING_PEAK", 18, 22))), "Time windows must cover all 24 local hours.");
    }

    // ----- Editing drafts -----

    @Test
    void editingAnswers404ForAnUnknownVersion() {
        UUID id = UUID.randomUUID();
        when(store.find(id)).thenReturn(Optional.empty());

        assertStatus(() -> tariffs.update(id, draft(FAR_FUTURE, null, openSlabs(), fullDay()), actor, REQUEST),
                HttpStatus.NOT_FOUND, "Tariff version was not found.");
    }

    @Test
    void editingIsLimitedToUnpublishedDraftsWithTheSameCodeAndCategory() {
        String detail = "Only unpublished drafts can be edited. Keep the existing code and connection category.";
        var input = draft(FAR_FUTURE, null, openSlabs(), fullDay());
        var published = plan("DOM-2099", "DOMESTIC", FAR_FUTURE, null, true, fullDay());
        var otherCode = plan("DOM-OLD", "DOMESTIC", FAR_FUTURE, null, false, fullDay());
        var otherCategory = plan("DOM-2099", "COMMERCIAL", FAR_FUTURE, null, false, fullDay());

        for (var previous : List.of(published, otherCode, otherCategory)) {
            when(store.find(previous.id())).thenReturn(Optional.of(previous));
            assertStatus(() -> tariffs.update(previous.id(), input, actor, REQUEST), HttpStatus.CONFLICT, detail);
        }
        verify(store, never()).update(any());
    }

    @Test
    void editingKeepsTheVersionAndValidatesTheDraft() {
        var previous = plan("DOM-2099", "DOMESTIC", FAR_FUTURE, null, false, fullDay());
        when(store.find(previous.id())).thenReturn(Optional.of(previous));

        var updated = tariffs.update(previous.id(), draft(FAR_FUTURE.plusMonths(1), null, openSlabs(), fullDay()), actor,
                REQUEST);

        assertThat(updated.id()).isEqualTo(previous.id());
        assertThat(updated.version()).isEqualTo(previous.version());
        assertThat(updated.effectiveFrom()).isEqualTo(FAR_FUTURE.plusMonths(1));
        verify(store).update(updated);
        verify(events).publishEvent(any(AuditAction.class));
    }

    @Test
    void editingRefusesAnInvalidDraft() {
        var previous = plan("DOM-2099", "DOMESTIC", FAR_FUTURE, null, false, fullDay());
        when(store.find(previous.id())).thenReturn(Optional.of(previous));

        assertStatus(() -> tariffs.update(previous.id(), draft(FAR_FUTURE, null, List.of(slab("0", "100")), fullDay()),
                actor, REQUEST), HttpStatus.BAD_REQUEST, "The last slab must have an open upper boundary.");
        verify(store, never()).update(any());
    }

    // ----- Publishing -----

    @Test
    void activatingAPublishedVersionReturnsItUnchanged() {
        var active = plan("DOM-2020", "DOMESTIC", LocalDate.of(2020, 1, 1), null, true, fullDay());
        when(store.find(active.id())).thenReturn(Optional.of(active));

        assertThat(tariffs.activate(active.id(), actor, REQUEST)).isSameAs(active);
        verify(store, never()).activate(any());
        verifyNoInteractions(events);
    }

    @Test
    void aBackdatedVersionCannotReplaceTheCurrentTariff() {
        var backdated = plan("DOM-2020", "DOMESTIC", LocalDate.of(2020, 1, 1), null, false, fullDay());
        when(store.find(backdated.id())).thenReturn(Optional.of(backdated));
        when(store.on(eq("DOMESTIC"), any(LocalDate.class))).thenReturn(Optional.of(backdated));

        assertStatus(() -> tariffs.activate(backdated.id(), actor, REQUEST), HttpStatus.CONFLICT,
                "A replacement tariff must start on or after the current date.");
        verify(store, never()).closePrevious(any(), any(), any());
    }

    @Test
    void aBackdatedVersionMayStartACategoryWithoutACurrentTariff() {
        var backdated = plan("IND-2020", "INDUSTRIAL", LocalDate.of(2020, 1, 1), null, false, fullDay());
        var activated = plan(backdated.id(), "IND-2020", "INDUSTRIAL", LocalDate.of(2020, 1, 1), null, true, fullDay());
        when(store.find(backdated.id())).thenReturn(Optional.of(backdated), Optional.of(backdated),
                Optional.of(activated));
        when(store.on(eq("INDUSTRIAL"), any(LocalDate.class))).thenReturn(Optional.empty());

        assertThat(tariffs.activate(backdated.id(), actor, REQUEST)).isSameAs(activated);
        verify(store).closePrevious("IND-2020", "INDUSTRIAL", LocalDate.of(2020, 1, 1));
        verify(store).activate(backdated.id());
        var audit = ArgumentCaptor.forClass(AuditAction.class);
        verify(events).publishEvent(audit.capture());
        assertThat(audit.getValue().action()).isEqualTo("TARIFF_VERSION_ACTIVATED");
    }

    @Test
    void aFutureVersionClosesThePreviousOneAndIsActivated() {
        var future = plan("DOM-2099", "DOMESTIC", FAR_FUTURE, null, false, fullDay());
        var activated = plan(future.id(), "DOM-2099", "DOMESTIC", FAR_FUTURE, null, true, fullDay());
        when(store.find(future.id())).thenReturn(Optional.of(future), Optional.of(future), Optional.of(activated));

        assertThat(tariffs.activate(future.id(), actor, REQUEST).active()).isTrue();
        verify(store).lock("DOMESTIC");
        verify(store).closePrevious("DOM-2099", "DOMESTIC", FAR_FUTURE);
        verify(store, never()).on(any(), any());
    }

    @Test
    void aVersionThatOverlapsAnotherActiveTariffIsNotActivated() {
        var future = plan("DOM-2099", "DOMESTIC", FAR_FUTURE, FAR_FUTURE.plusYears(1), false, fullDay());
        when(store.find(future.id())).thenReturn(Optional.of(future));
        when(store.overlaps(future.id(), "DOMESTIC", FAR_FUTURE, FAR_FUTURE.plusYears(1))).thenReturn(true);

        assertStatus(() -> tariffs.activate(future.id(), actor, REQUEST), HttpStatus.CONFLICT,
                "This version overlaps another active tariff for the same connection category.");
        verify(store, never()).activate(any());
    }

    // ----- Plans for a meter -----

    @Test
    void usesTheCategoryTariffWhenTheMeterHasNoOverride() {
        var category = plan("DOM-2020", "DOMESTIC", LocalDate.of(2020, 1, 1), null, true, fullDay());
        when(store.on("DOMESTIC", LocalDate.of(2025, 6, 1))).thenReturn(Optional.of(category));

        assertThat(tariffs.applicablePlan(null, "DOMESTIC", LocalDate.of(2025, 6, 1))).isSameAs(category);
        verify(store, never()).find(any());
    }

    @Test
    void usesAnActiveOverrideThatIsInEffectOnTheDate() {
        var date = LocalDate.of(2025, 6, 1);
        var openEnded = plan("PILOT-A", "DOMESTIC", LocalDate.of(2025, 1, 1), null, true, fullDay());
        var bounded = plan("PILOT-B", "DOMESTIC", date, date.plusDays(1), true, fullDay());
        when(store.find(openEnded.id())).thenReturn(Optional.of(openEnded));
        when(store.find(bounded.id())).thenReturn(Optional.of(bounded));

        assertThat(tariffs.applicablePlan(openEnded.id(), "DOMESTIC", date)).isSameAs(openEnded);
        assertThat(tariffs.applicablePlan(bounded.id(), "DOMESTIC", date)).isSameAs(bounded);
        verify(store, never()).on(any(), any());
    }

    @Test
    void fallsBackToTheCategoryTariffWhenTheOverrideDoesNotApply() {
        var date = LocalDate.of(2025, 6, 1);
        var category = plan("DOM-2020", "DOMESTIC", LocalDate.of(2020, 1, 1), null, true, fullDay());
        var inactive = plan("PILOT-A", "DOMESTIC", LocalDate.of(2025, 1, 1), null, false, fullDay());
        var notYet = plan("PILOT-B", "DOMESTIC", date.plusDays(1), null, true, fullDay());
        var ended = plan("PILOT-C", "DOMESTIC", LocalDate.of(2025, 1, 1), date, true, fullDay());
        UUID missing = UUID.randomUUID();
        when(store.on("DOMESTIC", date)).thenReturn(Optional.of(category));
        when(store.find(missing)).thenReturn(Optional.empty());
        for (var override : List.of(inactive, notYet, ended)) {
            when(store.find(override.id())).thenReturn(Optional.of(override));
        }

        for (UUID id : List.of(inactive.id(), notYet.id(), ended.id(), missing)) {
            assertThat(tariffs.applicablePlan(id, "DOMESTIC", date)).isSameAs(category);
        }
    }

    @Test
    void answers404WhenNoTariffAppliesOnTheDate() {
        when(store.on("INDUSTRIAL", LocalDate.of(1999, 1, 1))).thenReturn(Optional.empty());

        assertStatus(() -> tariffs.applicablePlan("INDUSTRIAL", LocalDate.of(1999, 1, 1)), HttpStatus.NOT_FOUND,
                "No tariff applies on the requested date.");
    }

    @Test
    void listsTheActiveTariffsForTodayAndAllVersions() {
        var plans = List.of(plan("DOM-2020", "DOMESTIC", LocalDate.of(2020, 1, 1), null, true, fullDay()));
        when(store.on(any(LocalDate.class))).thenReturn(plans);
        when(store.list()).thenReturn(plans);

        assertThat(tariffs.active()).isEqualTo(plans);
        assertThat(tariffs.all()).isEqualTo(plans);
    }

    // ----- What-if simulation -----

    @Test
    void simulationNeedsACompleteHistoricalMonth() {
        UUID user = UUID.randomUUID();
        var meter = meter(null, false);
        when(meters.customerMeter(user, meter.id())).thenReturn(meter);
        String detail = "Select a complete historical billing month.";

        assertStatus(() -> tariffs.simulate(user, simulation(meter, YearMonth.of(2999, 1), null, null, null)),
                HttpStatus.CONFLICT, detail);
        assertStatus(() -> tariffs.simulate(user, simulation(meter, YearMonth.of(1999, 12), null, null, null)),
                HttpStatus.CONFLICT, detail);
        verifyNoInteractions(usage);
    }

    @Test
    void simulationDefaultsToLastMonthAndNeedsEveryHour() {
        UUID user = UUID.randomUUID();
        var meter = meter(null, false);
        when(meters.customerMeter(user, meter.id())).thenReturn(meter);
        when(store.on(eq("DOMESTIC"), any(LocalDate.class))).thenReturn(Optional.of(touPlan(null)));
        when(usage.intervalReadings(eq(meter.id()), any(), any())).thenReturn(List.of());

        assertStatus(() -> tariffs.simulate(user, simulation(meter, null, null, null, null)), HttpStatus.CONFLICT,
                "This simulation requires all hourly readings for the selected month.");
    }

    @Test
    void simulationLeavesOutFlaggedHours() {
        UUID user = UUID.randomUUID();
        var meter = meter(null, false);
        when(meters.customerMeter(user, meter.id())).thenReturn(meter);
        when(store.on("DOMESTIC", JANUARY_2025.atDay(1))).thenReturn(Optional.of(touPlan(null)));
        var readings = new ArrayList<>(month(JANUARY_2025, "1"));
        var first = readings.getFirst();
        readings.set(0, new Reading(first.start(), first.importKwh(), ZERO, null, null, "AMI_STREAM", "FLAGGED"));
        when(usage.intervalReadings(eq(meter.id()), any(), any())).thenReturn(readings);

        assertStatus(() -> tariffs.simulate(user, simulation(meter, JANUARY_2025, null, null, null)),
                HttpStatus.CONFLICT, "This simulation requires all hourly readings for the selected month.");
    }

    @Test
    void simulationRefusesAMonthThatSpansTwoTariffVersions() {
        UUID user = UUID.randomUUID();
        var meter = meter(null, false);
        when(meters.customerMeter(user, meter.id())).thenReturn(meter);
        when(store.on("DOMESTIC", JANUARY_2025.atDay(1))).thenReturn(Optional.of(touPlan(LocalDate.of(2025, 1, 15))));

        assertStatus(() -> tariffs.simulate(user, simulation(meter, JANUARY_2025, null, null, null)),
                HttpStatus.CONFLICT, "This month spans more than one tariff version.");
        verifyNoInteractions(usage);
    }

    @Test
    void simulationWithoutChangesSavesNothing() {
        UUID user = UUID.randomUUID();
        var meter = meter(null, false);
        when(meters.customerMeter(user, meter.id())).thenReturn(meter);
        // The version ends exactly when the month does, so the month uses one version.
        var plan = touPlan(LocalDate.of(2025, 2, 1));
        when(store.on("DOMESTIC", JANUARY_2025.atDay(1))).thenReturn(Optional.of(plan));
        when(usage.intervalReadings(meter.id(), Instant.parse("2024-12-31T18:30:00Z"),
                Instant.parse("2025-01-31T18:30:00Z"))).thenReturn(month(JANUARY_2025, "1"));

        var result = tariffs.simulate(user, simulation(meter, JANUARY_2025, null, null, new BigDecimal("50000")));

        assertThat(result.month()).isEqualTo(JANUARY_2025);
        assertThat(result.tariffPlanId()).isEqualTo(plan.id());
        assertThat(result.intervalCount()).isEqualTo(744);
        assertThat(result.baseline().importedKwh()).isEqualByComparingTo("744");
        assertThat(result.projected().totalInr()).isEqualByComparingTo(result.baseline().totalInr());
        assertThat(result.annualizedSavingsInr()).isEqualByComparingTo("0");
        assertThat(result.solarPaybackYears()).isNull();
    }

    @Test
    void shiftingPeakLoadToSolarHoursKeepsTheEnergyAndLowersTheBill() {
        UUID user = UUID.randomUUID();
        var meter = meter(null, false);
        when(meters.customerMeter(user, meter.id())).thenReturn(meter);
        when(store.on("DOMESTIC", JANUARY_2025.atDay(1))).thenReturn(Optional.of(touPlan(null)));
        when(usage.intervalReadings(eq(meter.id()), any(), any())).thenReturn(month(JANUARY_2025, "1.5"));

        var result = tariffs.simulate(user, simulation(meter, JANUARY_2025, new BigDecimal("30"), null,
                new BigDecimal("50000")));

        assertThat(result.projected().importedKwh()).isEqualByComparingTo(result.baseline().importedKwh());
        assertThat(result.projected().totalInr()).isLessThan(result.baseline().totalInr());
        assertThat(result.annualizedSavingsInr()).isEqualByComparingTo(
                result.baseline().totalInr().subtract(result.projected().totalInr()).multiply(BigDecimal.valueOf(12)));
        // Without rooftop solar there is no payback period, even with an installed cost.
        assertThat(result.solarPaybackYears()).isNull();
    }

    @Test
    void loadShiftingNeedsASolarWindowToMoveLoadInto() {
        UUID user = UUID.randomUUID();
        var meter = meter(null, false);
        when(meters.customerMeter(user, meter.id())).thenReturn(meter);
        var flat = new TariffPlan(UUID.randomUUID(), "FLAT", 1, "Flat", "DOMESTIC", LocalDate.of(2020, 1, 1), null,
                ZERO, ZERO, ZERO, ZERO, ZERO, SolarPolicy.CARRY_FORWARD, ZERO, ZERO, 0, true, touPlan(null).slabs(),
                // Stored windows need not be listed from midnight.
                List.of(new TariffPlan.TimeWindow("EVENING_PEAK", 18, 24, new BigDecimal("1.2")),
                        new TariffPlan.TimeWindow("NORMAL", 0, 18, BigDecimal.ONE)));
        when(store.on("DOMESTIC", JANUARY_2025.atDay(1))).thenReturn(Optional.of(flat));
        when(usage.intervalReadings(eq(meter.id()), any(), any())).thenReturn(month(JANUARY_2025, "1"));

        var result = tariffs.simulate(user, simulation(meter, JANUARY_2025, new BigDecimal("50"), null, null));

        assertThat(result.projected().totalInr()).isEqualByComparingTo(result.baseline().totalInr());
    }

    @Test
    void rooftopSolarExportsSurplusAndReportsAPaybackPeriod() {
        UUID user = UUID.randomUUID();
        var meter = meter(null, false);
        when(meters.customerMeter(user, meter.id())).thenReturn(meter);
        when(store.on("DOMESTIC", JANUARY_2025.atDay(1))).thenReturn(Optional.of(touPlan(null)));
        when(usage.intervalReadings(eq(meter.id()), any(), any())).thenReturn(month(JANUARY_2025, "0.5"));

        var result = tariffs.simulate(user, simulation(meter, JANUARY_2025, new BigDecimal("10"), new BigDecimal("3"),
                new BigDecimal("150000")));

        assertThat(result.projected().exportedKwh()).isPositive();
        assertThat(result.projected().importedKwh()).isLessThan(result.baseline().importedKwh());
        assertThat(result.annualizedSavingsInr()).isPositive();
        assertThat(result.solarPaybackYears()).isEqualByComparingTo(
                new BigDecimal("150000").divide(result.annualizedSavingsInr(), 2, RoundingMode.HALF_UP));
    }

    @Test
    void rooftopSolarWithoutAnInstalledCostHasNoPaybackPeriod() {
        UUID user = UUID.randomUUID();
        UUID override = UUID.randomUUID();
        var meter = meter(override, true);
        when(meters.customerMeter(user, meter.id())).thenReturn(meter);
        when(store.find(override)).thenReturn(Optional.empty());
        when(store.on("DOMESTIC", JANUARY_2025.atDay(1))).thenReturn(Optional.of(touPlan(null)));
        when(usage.intervalReadings(eq(meter.id()), any(), any())).thenReturn(month(JANUARY_2025, "0.5"));

        var result = tariffs.simulate(user, simulation(meter, JANUARY_2025, null, new BigDecimal("3"), null));

        assertThat(result.annualizedSavingsInr()).isPositive();
        assertThat(result.solarPaybackYears()).isNull();
    }

    // ----- Helpers -----

    private void assertInvalid(TariffRequests.Draft input, String detail) {
        assertStatus(() -> tariffs.create(input, actor, REQUEST), HttpStatus.BAD_REQUEST, detail);
        verify(store, never()).insert(any(), any());
    }

    private static void assertStatus(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, HttpStatus status,
            String detail) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ResponseStatusException.class, error -> {
            assertThat(error.getStatusCode()).isEqualTo(status);
            assertThat(error.getReason()).isEqualTo(detail);
        });
    }

    private static TariffRequests.Draft draft(LocalDate from, LocalDate to, List<TariffRequests.Slab> slabs,
            List<TariffRequests.Window> windows) {
        return new TariffRequests.Draft("DOM-2099", "  Domestic 2099 ", "DOMESTIC", from, to, new BigDecimal("10"),
                new BigDecimal("0.25"), new BigDecimal("16"), ZERO, new BigDecimal("3"), SolarPolicy.CARRY_FORWARD,
                new BigDecimal("0.05"), new BigDecimal("5"), 15, slabs, windows);
    }

    private static List<TariffRequests.Slab> openSlabs() {
        return List.of(slab("0", "100"), slab("100", null));
    }

    private static TariffRequests.Slab slab(String from, String until) {
        return new TariffRequests.Slab(new BigDecimal(from), until == null ? null : new BigDecimal(until),
                BigDecimal.valueOf(5));
    }

    private static List<TariffRequests.Window> fullDay() {
        return List.of(window("NORMAL", 0, 9), window("SOLAR_OFF_PEAK", 9, 17), window("NORMAL", 17, 18),
                window("EVENING_PEAK", 18, 22), window("NORMAL", 22, 24));
    }

    private static TariffRequests.Window window(String name, int start, int end) {
        return new TariffRequests.Window(name, start, end, BigDecimal.ONE);
    }

    private static TariffPlan plan(String code, String type, LocalDate from, LocalDate to, boolean active,
            List<TariffRequests.Window> windows) {
        return plan(UUID.randomUUID(), code, type, from, to, active, windows);
    }

    private static TariffPlan plan(UUID id, String code, String type, LocalDate from, LocalDate to, boolean active,
            List<TariffRequests.Window> windows) {
        return new TariffPlan(id, code, 2, "Plan " + code, type, from, to, ZERO, ZERO, ZERO, ZERO, ZERO,
                SolarPolicy.CARRY_FORWARD, ZERO, ZERO, 0, active,
                List.of(new TariffPlan.Slab(ZERO, null, BigDecimal.ONE)),
                windows.stream().map(w -> new TariffPlan.TimeWindow(w.name(), w.startHour(), w.endHour(),
                        w.rateMultiplier())).toList());
    }

    /** Slab and time-of-day rates like the demo domestic tariff, with cheaper solar hours and a dearer evening. */
    private static TariffPlan touPlan(LocalDate effectiveTo) {
        return new TariffPlan(UUID.randomUUID(), "DOM-TOU", 1, "Domestic", "DOMESTIC", LocalDate.of(2020, 1, 1),
                effectiveTo, new BigDecimal("10"), ZERO, ZERO, ZERO, new BigDecimal("3"), SolarPolicy.CASH_CREDIT,
                ZERO, ZERO, 0, true,
                List.of(new TariffPlan.Slab(ZERO, BigDecimal.valueOf(100), BigDecimal.valueOf(3)),
                        new TariffPlan.Slab(BigDecimal.valueOf(100), BigDecimal.valueOf(300), BigDecimal.valueOf(5)),
                        new TariffPlan.Slab(BigDecimal.valueOf(300), null, BigDecimal.valueOf(7))),
                List.of(new TariffPlan.TimeWindow("NORMAL", 0, 9, BigDecimal.ONE),
                        new TariffPlan.TimeWindow("SOLAR_OFF_PEAK", 9, 17, new BigDecimal("0.8")),
                        new TariffPlan.TimeWindow("NORMAL", 17, 18, BigDecimal.ONE),
                        new TariffPlan.TimeWindow("EVENING_PEAK", 18, 22, new BigDecimal("1.2")),
                        new TariffPlan.TimeWindow("NORMAL", 22, 24, BigDecimal.ONE)));
    }

    /** Every hour of a month in Asia/Kolkata with the same import and no export. */
    private static List<Reading> month(YearMonth month, String importKwh) {
        var readings = new ArrayList<Reading>();
        Instant hour = month.atDay(1).atStartOfDay(TariffCalculator.INDIA).toInstant();
        Instant end = month.plusMonths(1).atDay(1).atStartOfDay(TariffCalculator.INDIA).toInstant();
        for (; hour.isBefore(end); hour = hour.plusSeconds(3600)) {
            readings.add(new Reading(hour, new BigDecimal(importKwh), ZERO, null, null, "AMI_STREAM", "VALID"));
        }
        return readings;
    }

    private static Meter meter(UUID tariffPlanId, boolean netMetering) {
        return new Meter(UUID.randomUUID(), UUID.randomUUID(), "M-TEST-01", "DOMESTIC", new BigDecimal("3"), netMetering,
                netMetering ? new BigDecimal("3") : null, tariffPlanId, "ACTIVE",
                OffsetDateTime.parse("2024-01-01T00:00:00Z"), 1);
    }

    private static TariffRequests.Simulation simulation(Meter meter, YearMonth month, BigDecimal loadShiftPct,
            BigDecimal rooftopSolarKw, BigDecimal installedCostInr) {
        return new TariffRequests.Simulation(meter.id(), month, loadShiftPct, rooftopSolarKw, installedCostInr);
    }
}
