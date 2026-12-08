package com.powerbill.analytics.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.powerbill.analytics.AnalyticsEvents;
import com.powerbill.billing.BillingLedger;
import com.powerbill.consumer.AccountDirectory;
import com.powerbill.consumer.AccountDirectory.ServicePoint;
import com.powerbill.metering.AnomalyRegistry;
import com.powerbill.metering.MeterUsage;
import com.powerbill.support.SupportDirectory;
import com.powerbill.tariff.TariffPlan;
import com.powerbill.tariff.TariffPricing;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/**
 * What the assistant is told: the customer context built from bills, tariff, forecast, usage, complaints and
 * outages; the chat and triage requests; anomaly recording; and the budget alerts that are skipped. Every data source
 * and the ML client are mocked.
 */
class AiServiceGroundingTests {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final AccountDirectory accounts = mock(AccountDirectory.class);
    private final MeterUsage usage = mock(MeterUsage.class);
    private final BillingLedger billing = mock(BillingLedger.class);
    private final SupportDirectory support = mock(SupportDirectory.class);
    private final AnomalyRegistry anomalies = mock(AnomalyRegistry.class);
    private final TariffPricing pricing = mock(TariffPricing.class);
    private final ForecastService forecasts = mock(ForecastService.class);
    private final MlClient ml = mock(MlClient.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final AiService ai = new AiService(accounts, usage, billing, support, anomalies, pricing, forecasts, ml,
            events, metrics);
    private final AccountDirectory.Account account = account(null);
    private final ServicePoint point = point(account);

    // ----- Customer context -----

    @Test
    void theContextCarriesTheLatestThreeBillsOfThisMeterTariffForecastAndUsage() {
        stubContext();
        when(forecasts.forecast(eq(point), any(), eq("corr"))).thenReturn(forecast(4, new BigDecimal("300"), "2600"));

        var context = ai.customerContext(account, point, "corr");

        assertThat(accountOf(context)).containsEntry("monthlyBudgetInr", "not set").containsEntry("name", "Lata Pillai");
        assertThat((List<?>) context.get("bills")).hasSize(3);
        assertThat(map(context, "tariff")).containsEntry("name", "Domestic LT");
        assertThat(map(context, "forecast")).containsEntry("daysToNextSlab", 4)
                .containsEntry("nextSlabAtKwh", new BigDecimal("300")).containsEntry("model", "lightgbm");
        assertThat(map(context, "last30DaysTodKwh")).containsOnly(Map.entry("PEAK", new BigDecimal("6.00")));
        assertThat(context.get("last30DaysImportKwh")).isEqualTo(new BigDecimal("8.00"));
        assertThat(context.get("openComplaints")).isEqualTo(2);
        @SuppressWarnings("unchecked")
        var outages = (List<Map<String, Object>>) context.get("activeOutages");
        assertThat(outages.get(0)).containsEntry("estimatedRestorationAt", "2026-06-15T12:00:00Z");
        assertThat(outages.get(1)).doesNotContainKey("estimatedRestorationAt").containsEntry("status", "INVESTIGATING");
        verify(billing, never()).lineItems(OTHER_METER_BILL);
    }

    @Test
    void aForecastWithoutAComingSlabSaysNoneAndABudgetIsPassedAsANumber() {
        var budgeted = account(new BigDecimal("1800"));
        var budgetedPoint = point(budgeted);
        stubContextFor(budgeted, budgetedPoint);
        when(forecasts.forecast(eq(budgetedPoint), any(), any())).thenReturn(forecast(null, null, "1500"));

        var context = ai.customerContext(budgeted, budgetedPoint, "corr");

        assertThat(accountOf(context)).containsEntry("monthlyBudgetInr", new BigDecimal("1800"));
        assertThat(map(context, "forecast")).containsEntry("daysToNextSlab", "none")
                .containsEntry("nextSlabAtKwh", "none");
    }

    @Test
    void theContextLeavesTheForecastOutWhenItCannotBeComputed() {
        stubContext();
        when(forecasts.forecast(any(), any(), any())).thenThrow(new IllegalStateException("no plan"));

        var context = ai.customerContext(account, point, "corr");

        assertThat(context).doesNotContainKey("forecast").containsKeys("tariff", "bills", "meterAnomalies");
    }

    // ----- Chat -----

    @Test
    void chatSendsOnlyTheLastSixTurnsWithTheGroundedContext() {
        stubContext();
        var answer = JSON.createObjectNode().put("reply", "Your bill is higher because of the peak window.");
        when(ml.post(eq("/ml/v1/copilot/respond"), any(), eq("corr"))).thenReturn(Optional.of(answer));
        var history = new ArrayList<Map<String, String>>();
        for (int turn = 1; turn <= 8; turn++) {
            history.add(Map.of("role", "user", "content", "turn " + turn));
        }

        assertThat(ai.chat(account, point, "Why is my bill high?", history, "corr")).isSameAs(answer);

        var request = sentTo("/ml/v1/copilot/respond");
        assertThat(request).containsEntry("message", "Why is my bill high?").containsEntry("audience", "CUSTOMER");
        assertThat((List<?>) request.get("history")).hasSize(6).first().isEqualTo(Map.of("role", "user", "content",
                "turn 3"));
        assertThat(request).containsKey("context");
    }

    @Test
    void chatWithoutHistorySendsAnEmptyListAndAnUnavailableModelIs503() {
        stubContext();
        when(ml.post(any(), any(), any())).thenReturn(Optional.empty());

        assertStatus(() -> ai.chat(account, point, "Hello", null, "corr"), HttpStatus.SERVICE_UNAVAILABLE,
                "The Energy Explainer is unavailable.");
        assertThat((List<?>) sentTo("/ml/v1/copilot/respond").get("history")).isEmpty();
    }

    // ----- Triage -----

    @Test
    void triageOfAnUnknownComplaintIs404() {
        assertStatus(() -> ai.triage(UUID.randomUUID(), "corr"), HttpStatus.NOT_FOUND, "Complaint was not found.");
        verifyNoInteractions(ml);
    }

    @Test
    void triageUsesTheComplaintsMeterAndAttachesItsBill() {
        stubContext();
        UUID billId = UUID.randomUUID();
        var complaint = complaint(point.meterId(), billId);
        when(support.complaint(complaint.id())).thenReturn(Optional.of(complaint));
        when(accounts.findAccount(account.id())).thenReturn(Optional.of(account));
        when(accounts.servicePoint(point.meterId())).thenReturn(point);
        when(billing.header(billId)).thenReturn(Optional.of(bill(billId, point.meterId())));
        var verdict = JSON.createObjectNode().put("category", "BILLING");
        when(ml.post(eq("/ml/v1/copilot/triage"), any(), eq("corr"))).thenReturn(Optional.of(verdict));

        assertThat(ai.triage(complaint.id(), "corr")).isSameAs(verdict);

        var request = sentTo("/ml/v1/copilot/triage");
        assertThat(request.get("complaint")).isSameAs(complaint);
        assertThat(map(request, "context")).containsKey("tariff");
        assertThat(map(request, "linkedBill")).containsKeys("bill", "lineItems");
        verify(accounts, never()).servicePoints(any());
    }

    @Test
    void triageFallsBackToTheAccountsFirstMeterAndSkipsAMissingBill() {
        stubContext();
        UUID billId = UUID.randomUUID();
        var complaint = complaint(null, billId);
        when(support.complaint(complaint.id())).thenReturn(Optional.of(complaint));
        when(accounts.findAccount(account.id())).thenReturn(Optional.of(account));
        when(accounts.servicePoints(account.id())).thenReturn(List.of(point));
        when(billing.header(billId)).thenReturn(Optional.empty());
        when(ml.post(any(), any(), any())).thenReturn(Optional.of(JSON.createObjectNode()));

        ai.triage(complaint.id(), "corr");

        var request = sentTo("/ml/v1/copilot/triage");
        assertThat(map(request, "context")).containsKey("meter");
        assertThat(request).doesNotContainKey("linkedBill");
    }

    @Test
    void triageWithoutAnyMeterSendsAnEmptyContextAndAnUnavailableModelIs503() {
        var complaint = complaint(null, null);
        when(support.complaint(complaint.id())).thenReturn(Optional.of(complaint));
        when(accounts.findAccount(account.id())).thenReturn(Optional.of(account));
        when(accounts.servicePoints(account.id())).thenReturn(List.of());
        when(ml.post(any(), any(), any())).thenReturn(Optional.empty());

        assertStatus(() -> ai.triage(complaint.id(), "corr"), HttpStatus.SERVICE_UNAVAILABLE,
                "The triage assistant is unavailable.");
        assertThat(map(sentTo("/ml/v1/copilot/triage"), "context")).isEmpty();
        verify(billing, never()).header(any());
    }

    // ----- Anomaly scan -----

    @Test
    void aDisabledModelScansNothing() {
        when(ml.enabled()).thenReturn(false);

        assertThat(ai.scanAnomalies("corr")).isZero();
        verifyNoInteractions(accounts, usage);
    }

    @Test
    void metersWithLessThanThreeWeeksOfValidReadingsAreSkipped() {
        when(ml.enabled()).thenReturn(true);
        when(accounts.billableServicePoints()).thenReturn(List.of(point));
        // 22 days of hourly readings, but 30 are flagged, leaving fewer than 21 full days.
        when(usage.intervalReadings(eq(point.meterId()), any(), any())).thenReturn(readings(24 * 22, 30));

        assertThat(ai.scanAnomalies("corr")).isZero();
        verify(ml, never()).post(any(), any(), any());
    }

    @Test
    void detectedAnomaliesAreRecordedOnceWithTheirReasons() {
        when(ml.enabled()).thenReturn(true);
        when(accounts.billableServicePoints()).thenReturn(List.of(point));
        when(usage.intervalReadings(eq(point.meterId()), any(), any())).thenReturn(readings(24 * 22, 10));
        var response = JSON.createObjectNode();
        var found = response.putArray("anomalies");
        for (String type : List.of("SPIKE", "FLATLINE")) {
            var anomaly = found.addObject().put("windowStart", "2026-06-01T00:00:00Z")
                    .put("windowEnd", "2026-06-01T06:00:00Z").put("anomalyType", type).put("severity", "HIGH")
                    .put("score", 0.93);
            anomaly.putArray("reasons").addObject().put("code", "Z_SCORE").put("detail", "Usage 6x the median");
        }
        when(ml.post(eq("/ml/v1/anomalies/detect"), any(), eq("corr"))).thenReturn(Optional.of(response));
        when(anomalies.record(any(), any(), any(), eq("SPIKE"), any(), any(), any(), eq("ML")))
                .thenReturn(Optional.of(UUID.randomUUID()));
        when(anomalies.record(any(), any(), any(), eq("FLATLINE"), any(), any(), any(), eq("ML")))
                .thenReturn(Optional.empty());

        assertThat(ai.scanAnomalies("corr")).isEqualTo(1);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<AnomalyRegistry.Reason>> reasons = ArgumentCaptor.forClass(List.class);
        verify(anomalies).record(eq(point.meterId()), eq(Instant.parse("2026-06-01T00:00:00Z")),
                eq(Instant.parse("2026-06-01T06:00:00Z")), eq("SPIKE"), eq("HIGH"), eq(new BigDecimal("0.93")),
                reasons.capture(), eq("ML"));
        assertThat(reasons.getValue()).containsExactly(new AnomalyRegistry.Reason("Z_SCORE", "Usage 6x the median"));
        assertThat(metrics.counter("powerbill.anomalies.detected").count()).isEqualTo(1.0);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> sent = ArgumentCaptor.forClass(Map.class);
        verify(ml).post(eq("/ml/v1/anomalies/detect"), sent.capture(), eq("corr"));
        assertThat((List<?>) sent.getValue().get("readings")).hasSize(24 * 22 - 10);
    }

    // ----- Budget alerts that are not sent -----

    @Test
    void noAlertIsSentWhenTheForecastFailsOrHasNoProjection() {
        var first = point(account);
        var second = point(account);
        when(accounts.billableServicePoints()).thenReturn(List.of(first, second));
        when(forecasts.forecast(eq(first), any(), anyString())).thenThrow(new IllegalStateException("no data"));
        when(forecasts.forecast(eq(second), any(), anyString())).thenReturn(forecast(1, BigDecimal.TEN, null));

        assertThat(ai.budgetAlerts("corr", LocalDate.of(2026, 6, 20))).isZero();
        verifyNoInteractions(events);
    }

    @Test
    void noAlertIsSentBelowBudgetWithNoSlabCloseOrWithAZeroBudget() {
        var withBudget = point(account(new BigDecimal("3000")));
        var zeroBudget = point(account(BigDecimal.ZERO));
        when(accounts.billableServicePoints()).thenReturn(List.of(withBudget, zeroBudget));
        when(forecasts.forecast(eq(withBudget), any(), anyString())).thenReturn(forecast(9, BigDecimal.TEN, "2000"));
        when(forecasts.forecast(eq(zeroBudget), any(), anyString())).thenReturn(forecast(null, null, "2000"));

        assertThat(ai.budgetAlerts("corr", LocalDate.of(2026, 6, 20))).isZero();
        verifyNoInteractions(events);
    }

    @Test
    void aSlabWarningWithinBudgetStillCarriesTheBudget() {
        var budgeted = point(account(new BigDecimal("3000")));
        when(accounts.billableServicePoints()).thenReturn(List.of(budgeted));
        when(forecasts.forecast(eq(budgeted), any(), anyString())).thenReturn(forecast(1, new BigDecimal("300.0"),
                "2000"));

        assertThat(ai.budgetAlerts("corr", LocalDate.of(2026, 6, 20))).isEqualTo(1);

        var alert = ArgumentCaptor.forClass(AnalyticsEvents.BudgetAlert.class);
        verify(events).publishEvent(alert.capture());
        assertThat(alert.getValue().kind()).isEqualTo("SLAB");
        assertThat(alert.getValue().budgetInr()).isEqualByComparingTo("3000");
        assertThat(alert.getValue().reason()).endsWith("300 kWh tomorrow.");
    }

    // ----- Helpers -----

    private static final UUID OTHER_METER_BILL = UUID.randomUUID();

    private void stubContext() {
        stubContextFor(account, point);
    }

    private void stubContextFor(AccountDirectory.Account owner, ServicePoint meter) {
        var bills = new ArrayList<BillingLedger.BillHeader>();
        bills.add(new BillingLedger.BillHeader(OTHER_METER_BILL, "INV-OTHER", owner.id(), UUID.randomUUID(),
                YearMonth.of(2026, 5), BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.TEN, BigDecimal.ZERO, "PAID",
                LocalDate.of(2026, 6, 15), BigDecimal.ZERO));
        for (int month = 5; month >= 2; month--) {
            bills.add(bill(UUID.randomUUID(), meter.meterId(), YearMonth.of(2026, month)));
        }
        when(billing.recentBills(owner.id(), 6)).thenReturn(bills);
        when(billing.lineItems(any())).thenReturn(List.of(new BillingLedger.LineItem("ENERGY", "Energy charge",
                new BigDecimal("300"), new BigDecimal("6.5"), new BigDecimal("1950"))));
        when(billing.receivables(owner.id())).thenReturn(new BillingLedger.Receivables(1, 0, new BigDecimal("2400"),
                BigDecimal.ZERO, LocalDate.of(2026, 6, 15)));
        when(pricing.applicablePlan(eq(meter.tariffPlanId()), eq("DOMESTIC"), any())).thenReturn(plan());
        when(usage.hourlyProfile(eq(meter.meterId()), any(), any())).thenReturn(List.of(
                new MeterUsage.HourlyUsage(3, new BigDecimal("2"), BigDecimal.ZERO),
                new MeterUsage.HourlyUsage(19, new BigDecimal("6"), BigDecimal.ZERO)));
        when(support.openComplaints(owner.id())).thenReturn(2);
        when(accounts.pincodes(owner.id())).thenReturn(List.of("411001"));
        when(support.activeOutages(List.of("411001"))).thenReturn(List.of(
                outage(OffsetDateTime.parse("2026-06-15T17:30:00+05:30"), "RESTORING"), outage(null, "INVESTIGATING")));
        when(anomalies.forMeter(meter.meterId(), 3)).thenReturn(List.of());
    }

    private Map<String, Object> sentTo(String path) {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> request = ArgumentCaptor.forClass(Map.class);
        verify(ml).post(eq(path), request.capture(), any());
        return request.getValue();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Map<String, Object> parent, String key) {
        return (Map<String, Object>) parent.get(key);
    }

    private static Map<String, Object> accountOf(Map<String, Object> context) {
        return map(context, "account");
    }

    private static ForecastService.Forecast forecast(Integer daysToNextSlab, BigDecimal nextSlabAt, String projected) {
        var bill = projected == null ? null : new ForecastService.Band(new BigDecimal(projected),
                new BigDecimal(projected), new BigDecimal(projected));
        var kwh = new ForecastService.Band(new BigDecimal("250"), new BigDecimal("280"), new BigDecimal("310"));
        return new ForecastService.Forecast(UUID.randomUUID(), "MTR-AI", "2026-06", LocalDate.of(2026, 6, 20), 19, 30,
                new BigDecimal("180"), BigDecimal.ZERO, kwh, bill, new BigDecimal("270"), nextSlabAt, daysToNextSlab,
                List.of(), "lightgbm", "ml", null, List.of());
    }

    private static List<MeterUsage.Reading> readings(int count, int flagged) {
        var readings = new ArrayList<MeterUsage.Reading>();
        Instant start = Instant.parse("2026-05-01T00:00:00Z");
        for (int hour = 0; hour < count; hour++) {
            readings.add(new MeterUsage.Reading(start.plus(Duration.ofHours(hour)), BigDecimal.ONE, BigDecimal.ZERO,
                    new BigDecimal("230"), new BigDecimal("0.95"), "SIMULATOR", hour < flagged ? "FLAGGED" : "VALID"));
        }
        return readings;
    }

    private SupportDirectory.ComplaintContext complaint(UUID meterId, UUID billId) {
        var at = OffsetDateTime.parse("2026-06-10T05:00:00Z");
        return new SupportDirectory.ComplaintContext(UUID.randomUUID(), "TKT-AI0001", account.id(), meterId, billId,
                "BILLING", "MEDIUM", "OPEN", "Bill too high", "Double the usual amount.", at, at.plusHours(48), false,
                List.of("Any update?"));
    }

    private BillingLedger.BillHeader bill(UUID id, UUID meterId) {
        return bill(id, meterId, YearMonth.of(2026, 5));
    }

    private BillingLedger.BillHeader bill(UUID id, UUID meterId, YearMonth period) {
        return new BillingLedger.BillHeader(id, "INV-" + period, account.id(), meterId, period, new BigDecimal("300"),
                BigDecimal.ZERO, new BigDecimal("2400"), BigDecimal.ZERO, "PAID", period.plusMonths(1).atDay(15),
                BigDecimal.ZERO);
    }

    private static SupportDirectory.Outage outage(OffsetDateTime eta, String status) {
        return new SupportDirectory.Outage(UUID.randomUUID(), "OUT-AI", "Feeder trip", "Fault on feeder 7.",
                "UNPLANNED", status, "West", "Pune", List.of("411001"), OffsetDateTime.parse("2026-06-15T05:00:00Z"),
                eta);
    }

    private static TariffPlan plan() {
        return new TariffPlan(UUID.randomUUID(), "DOM-LT", 1, "Domestic LT", "DOMESTIC", LocalDate.of(2026, 1, 1), null,
                new BigDecimal("40"), new BigDecimal("0.2"), new BigDecimal("16"), BigDecimal.ZERO, new BigDecimal("3"),
                TariffPlan.SolarPolicy.CARRY_FORWARD, new BigDecimal("0.05"), new BigDecimal("10"), 3, true,
                List.of(new TariffPlan.Slab(BigDecimal.ZERO, null, new BigDecimal("5"))),
                List.of(new TariffPlan.TimeWindow("PEAK", 18, 22, new BigDecimal("1.2"))));
    }

    private static AccountDirectory.Account account(BigDecimal budget) {
        return new AccountDirectory.Account(UUID.randomUUID(), UUID.randomUUID(), "PB-AI-01", "Lata Pillai",
                "RESIDENTIAL", "lata@example.test", "9000000010", "ACTIVE", budget);
    }

    private static ServicePoint point(AccountDirectory.Account owner) {
        return new ServicePoint(UUID.randomUUID(), "MTR-AI", "DOMESTIC", new BigDecimal("5"), false, null, "ACTIVE",
                UUID.randomUUID(), "Home", "1 Road", "Pune", "Maharashtra", "411001", "West", null, owner);
    }

    private static void assertStatus(ThrowingCallable call, HttpStatus status, String reason) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ResponseStatusException.class, error -> {
            assertThat(error.getStatusCode()).isEqualTo(status);
            assertThat(error.getReason()).isEqualTo(reason);
        });
    }
}
