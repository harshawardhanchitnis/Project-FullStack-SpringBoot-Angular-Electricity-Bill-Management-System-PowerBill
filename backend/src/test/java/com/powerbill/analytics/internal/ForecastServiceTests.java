package com.powerbill.analytics.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.powerbill.billing.BillingLedger;
import com.powerbill.consumer.AccountDirectory;
import com.powerbill.consumer.AccountDirectory.ServicePoint;
import com.powerbill.metering.MeterUsage;
import com.powerbill.tariff.TariffPlan;
import com.powerbill.tariff.TariffPricing;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The cycle forecast: the model path, the run-rate fallback, cache reuse and failure handling, solar netting and the
 * countdown to the next tariff slab. Meter data, the tariff engine, the ML client and the cache are mocked.
 */
class ForecastServiceTests {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final LocalDate TODAY = LocalDate.of(2026, 6, 10);
    private static final BigDecimal LOAD = new BigDecimal("5");

    private final MeterUsage usage = mock(MeterUsage.class);
    private final TariffPricing pricing = mock(TariffPricing.class);
    private final BillingLedger billing = mock(BillingLedger.class);
    private final MlClient ml = mock(MlClient.class);
    private final JsonCache cache = mock(JsonCache.class);
    private final ForecastService forecasts = new ForecastService(usage, pricing, billing, ml, cache);

    @Test
    void aModelForecastIsPricedThroughTheTariffAndCachedFor20Minutes() {
        var point = point(false);
        TariffPlan plan = plan("150");
        stubMeter(point, history(20), plan, fullShape());
        when(ml.post(eq("/ml/v1/forecast"), any(), eq("corr"))).thenReturn(Optional.of(modelResponse(true, 8)));
        stubQuotes(plan, false, BigDecimal.ZERO);

        var forecast = forecasts.forecast(point, TODAY, "corr");

        assertThat(forecast.source()).isEqualTo("ml");
        assertThat(forecast.model()).isEqualTo("lightgbm");
        assertThat(forecast.trendPct()).isEqualByComparingTo("3.5");
        assertThat(forecast.cycle()).isEqualTo("2026-06");
        assertThat(forecast.daysElapsed()).isEqualTo(9);
        assertThat(forecast.daysInCycle()).isEqualTo(30);
        assertThat(forecast.importKwhToDate()).isEqualByComparingTo("90");
        assertThat(forecast.projectedKwh().p10()).isEqualByComparingTo("270.00");
        assertThat(forecast.projectedKwh().p50()).isEqualByComparingTo("300.00");
        assertThat(forecast.projectedKwh().p90()).isEqualByComparingTo("340.00");
        assertThat(forecast.projectedBillInr().p10()).isEqualByComparingTo("1500");
        assertThat(forecast.projectedBillInr().p50()).isEqualByComparingTo("1700");
        assertThat(forecast.projectedBillInr().p90()).isEqualByComparingTo("1900");
        assertThat(forecast.projectedLineItems()).extracting(TariffPricing.Line::description)
                .containsExactly("p50 energy");
        assertThat(forecast.lastCycleKwh()).isEqualByComparingTo("110");
        assertThat(forecast.nextSlabAtKwh()).isEqualByComparingTo("150");
        assertThat(forecast.daysToNextSlab()).isEqualTo(5);
        assertThat(forecast.trajectory()).hasSize(21);
        verify(cache).put("forecast:" + point.meterId() + ":" + TODAY, forecast, Duration.ofMinutes(20));
        verify(billing, never()).openingCredit(any(), any());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> request = ArgumentCaptor.forClass(Map.class);
        verify(ml).post(eq("/ml/v1/forecast"), request.capture(), eq("corr"));
        assertThat(request.getValue()).containsEntry("asOf", "2026-06-10").containsEntry("cycleEnd", "2026-07-01")
                .containsEntry("meterId", point.meterId().toString());
        assertThat((List<?>) request.getValue().get("history")).hasSize(20);
    }

    @Test
    void eachBandIsPricedWithTheValidatedReadingsSoFarPlusSynthesisedHours() {
        var point = point(false);
        TariffPlan plan = plan("150");
        stubMeter(point, history(20), plan, fullShape());
        when(ml.post(any(), any(), any())).thenReturn(Optional.of(modelResponse(true, 8)));
        stubQuotes(plan, false, BigDecimal.ZERO);

        forecasts.forecast(point, TODAY, "corr");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<TariffPricing.Interval>> intervals = ArgumentCaptor.forClass(List.class);
        verify(pricing, times(3)).price(eq(plan), eq(LOAD), eq(false), eq(BigDecimal.ZERO), intervals.capture());
        var median = intervals.getAllValues().get(1);
        assertThat(median).hasSize(1 + 21 * 24);
        assertThat(median.getFirst().importKwh()).isEqualByComparingTo("0.8");
        assertThat(median.get(1).start()).isEqualTo(Instant.parse("2026-06-09T18:30:00Z"));
        BigDecimal firstDay = median.subList(1, 25).stream().map(TariffPricing.Interval::importKwh)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        // Each hour gets a 1/24 share rounded to four places, so the day adds up to 10 kWh within rounding.
        assertThat(firstDay).isCloseTo(BigDecimal.TEN, within(new BigDecimal("0.01")));
    }

    @Test
    void lessThanTwoWeeksOfHistoryUsesTheRunRateWithoutAskingTheModel() {
        var point = point(false);
        TariffPlan plan = plan("50");
        stubMeter(point, history(10), plan, List.of());
        stubQuotes(plan, false, BigDecimal.ZERO);

        var forecast = forecasts.forecast(point, TODAY, "corr");

        assertThat(forecast.source()).isEqualTo("fallback");
        assertThat(forecast.model()).isEqualTo("run-rate (14-day mean)");
        assertThat(forecast.trendPct()).isNull();
        assertThat(forecast.nextSlabAtKwh()).isNull();
        assertThat(forecast.daysToNextSlab()).isNull();
        verifyNoInteractions(ml);
        verify(cache).put(any(), eq(forecast), eq(Duration.ofMinutes(1)));
    }

    @Test
    void aModelOutageFallsBackToTheRunRateAndAFarSlabHasNoCountdown() {
        var point = point(false);
        TariffPlan plan = plan("1000");
        stubMeter(point, history(20), plan, fullShape());
        when(ml.post(any(), any(), any())).thenReturn(Optional.empty());
        stubQuotes(plan, false, BigDecimal.ZERO);

        var forecast = forecasts.forecast(point, TODAY, null);

        assertThat(forecast.source()).isEqualTo("fallback");
        assertThat(forecast.nextSlabAtKwh()).isEqualByComparingTo("1000");
        assertThat(forecast.daysToNextSlab()).isNull();
        verify(cache).put(any(), eq(forecast), eq(Duration.ofMinutes(1)));
    }

    @Test
    void modelQuantilesBelowZeroAreClampedAndAMissingTrendStaysEmpty() {
        var point = point(false);
        TariffPlan plan = plan("150");
        stubMeter(point, history(20), plan, fullShape());
        when(ml.post(any(), any(), any())).thenReturn(Optional.of(modelResponse(false, -3)));
        stubQuotes(plan, false, BigDecimal.ZERO);

        var forecast = forecasts.forecast(point, TODAY, "corr");

        assertThat(forecast.trendPct()).isNull();
        assertThat(forecast.trajectory()).allSatisfy(day -> assertThat(day.p10()).isEqualByComparingTo("0"));
    }

    @Test
    void netMeteredForecastsOffsetExportsAndCarriedCreditBeforeCountingDownToTheSlab() {
        var point = point(true);
        TariffPlan plan = plan("150");
        var shape = List.of(new MeterUsage.HourlyUsage(12, new BigDecimal("1"), new BigDecimal("4")),
                new MeterUsage.HourlyUsage(19, new BigDecimal("3"), BigDecimal.ZERO));
        stubMeter(point, history(20), plan, shape);
        when(billing.openingCredit(point.meterId(), YearMonth.of(2026, 6))).thenReturn(new BigDecimal("20"));
        when(ml.post(any(), any(), any())).thenReturn(Optional.of(modelResponse(true, 8)));
        stubQuotes(plan, true, new BigDecimal("20"));

        var forecast = forecasts.forecast(point, TODAY, "corr");

        assertThat(forecast.exportKwhToDate()).isEqualByComparingTo("18");
        // 90 imported - 18 exported - 20 credit = 52 to date, then 10 in and 2 out each day: 150 is reached on day 13.
        assertThat(forecast.daysToNextSlab()).isEqualTo(12);
        verify(pricing, times(3)).price(eq(plan), eq(LOAD), eq(true), eq(new BigDecimal("20")), anyList());
    }

    @Test
    void spreadsADayOverItsUsualHoursWithoutAddingEnergyForHoursMissingFromTheShape() {
        var day = LocalDate.of(2026, 6, 20);
        var partial = List.of(new MeterUsage.HourlyUsage(12, new BigDecimal("1"), new BigDecimal("4")),
                new MeterUsage.HourlyUsage(19, new BigDecimal("3"), BigDecimal.ZERO));

        var intervals = ForecastService.synthesize(day, BigDecimal.TEN, new BigDecimal("2"), partial);

        assertThat(intervals).hasSize(24);
        BigDecimal imported = intervals.stream().map(TariffPricing.Interval::importKwh)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(imported).isBetween(new BigDecimal("9.99"), new BigDecimal("10.01"));
        // 1 and 3 kWh at noon and 7 pm; each of the other 22 hours takes their average of 2, so 48 in all.
        assertThat(intervals.get(19).importKwh()).isEqualByComparingTo("0.6250");
        assertThat(intervals.get(12).importKwh()).isEqualByComparingTo("0.2083");
        assertThat(intervals.get(0).importKwh()).isEqualByComparingTo("0.4167");
        assertThat(intervals.get(12).exportKwh()).isEqualByComparingTo("2");
        assertThat(intervals.get(19).exportKwh()).isEqualByComparingTo("0");

        // With no shape at all, every hour gets an equal share.
        assertThat(ForecastService.synthesize(day, new BigDecimal("24"), BigDecimal.ZERO, List.of()))
                .allSatisfy(hour -> assertThat(hour.importKwh()).isEqualByComparingTo("1"));
    }

    @Test
    void aCachedForecastIsReturnedWithoutRecomputing() {
        var point = point(false);
        var cached = new ForecastService.Forecast(point.meterId(), "MTR-F", "2026-06", TODAY, 9, 30, BigDecimal.TEN,
                BigDecimal.ZERO, null, null, BigDecimal.ZERO, null, null, List.of(), "lightgbm", "ml", null, List.of());
        when(cache.read("forecast:" + point.meterId() + ":" + TODAY, ForecastService.Forecast.class))
                .thenReturn(Optional.of(cached));

        assertThat(forecasts.forecast(point, TODAY, "corr")).isSameAs(cached);
        verifyNoInteractions(usage, ml, pricing);
        verify(cache, never()).put(anyString(), any(), any());
    }

    @Test
    void aFailedComputationIsNotCachedAndTheNextRequestTriesAgain() {
        var point = point(false);
        TariffPlan plan = plan("150");
        stubMeter(point, history(10), plan, List.of());
        when(usage.dailyUsage(point.meterId(), TODAY.minusDays(400), TODAY))
                .thenThrow(new IllegalStateException("database unavailable")).thenReturn(history(10));
        stubQuotes(plan, false, BigDecimal.ZERO);

        assertThatThrownBy(() -> forecasts.forecast(point, TODAY, "corr")).isInstanceOf(IllegalStateException.class)
                .hasMessage("database unavailable");
        verify(cache, never()).put(anyString(), any(), any());

        assertThat(forecasts.forecast(point, TODAY, "corr").source()).isEqualTo("fallback");
        verify(usage, times(2)).dailyUsage(point.meterId(), TODAY.minusDays(400), TODAY);
    }

    // ----- Helpers -----

    private void stubMeter(ServicePoint point, List<MeterUsage.DailyUsage> history, TariffPlan plan,
            List<MeterUsage.HourlyUsage> shape) {
        when(usage.dailyUsage(point.meterId(), TODAY.minusDays(400), TODAY)).thenReturn(history);
        when(pricing.applicablePlan(null, "DOMESTIC", LocalDate.of(2026, 6, 1))).thenReturn(plan);
        Instant start = Instant.parse("2026-05-31T18:30:00Z");
        when(usage.intervalReadings(point.meterId(), start, Instant.parse("2026-06-09T18:30:00Z"))).thenReturn(List.of(
                new MeterUsage.Reading(start, new BigDecimal("0.8"), BigDecimal.ZERO, new BigDecimal("230"),
                        new BigDecimal("0.95"), "SIMULATOR", "VALID"),
                new MeterUsage.Reading(start.plusSeconds(3600), new BigDecimal("99"), BigDecimal.ZERO,
                        new BigDecimal("230"), new BigDecimal("0.95"), "SIMULATOR", "FLAGGED")));
        when(usage.hourlyProfile(point.meterId(), TODAY.minusDays(28), TODAY)).thenReturn(shape);
    }

    private void stubQuotes(TariffPlan plan, boolean netMetered, BigDecimal credit) {
        when(pricing.price(eq(plan), eq(LOAD), eq(netMetered), eq(credit), anyList()))
                .thenReturn(quote("1500", "p10 energy"), quote("1700", "p50 energy"), quote("1900", "p90 energy"));
    }

    private static TariffPricing.Quote quote(String total, String line) {
        return new TariffPricing.Quote(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                BigDecimal.ZERO, new BigDecimal(total),
                List.of(new TariffPricing.Line("ENERGY", line, BigDecimal.ONE, BigDecimal.ONE, new BigDecimal(total))));
    }

    /** Days up to yesterday at 10 kWh imported and 2 kWh exported. */
    private static List<MeterUsage.DailyUsage> history(int days) {
        var history = new ArrayList<MeterUsage.DailyUsage>();
        for (int back = days; back >= 1; back--) {
            history.add(new MeterUsage.DailyUsage(TODAY.minusDays(back), BigDecimal.TEN, new BigDecimal("2"), 96, 0));
        }
        return history;
    }

    /** Model bands for the 21 remaining days: P10 as given, P50 10 and P90 12, with calibrated cycle totals. */
    private static JsonNode modelResponse(boolean withTrend, int p10) {
        ObjectNode root = JSON.createObjectNode();
        var daily = root.putArray("daily");
        for (int index = 0; index < 21; index++) {
            daily.addObject().put("day", TODAY.plusDays(index).toString()).put("p10", p10).put("p50", 10).put("p90", 12);
        }
        root.put("model", "lightgbm");
        if (withTrend) {
            root.put("trendPct", 3.5);
        }
        root.put("predictedKwhP10", 180);
        root.put("predictedKwhP90", 250);
        return root;
    }

    private static List<MeterUsage.HourlyUsage> fullShape() {
        var shape = new ArrayList<MeterUsage.HourlyUsage>();
        for (int hour = 0; hour < 24; hour++) {
            shape.add(new MeterUsage.HourlyUsage(hour, BigDecimal.ONE, BigDecimal.ZERO));
        }
        return shape;
    }

    private static TariffPlan plan(String firstSlabUntil) {
        return new TariffPlan(UUID.randomUUID(), "DOM-LT", 1, "Domestic LT", "DOMESTIC", LocalDate.of(2026, 1, 1),
                null, new BigDecimal("40"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("3"),
                TariffPlan.SolarPolicy.CARRY_FORWARD, new BigDecimal("0.05"), new BigDecimal("10"), 3, true,
                List.of(new TariffPlan.Slab(BigDecimal.ZERO, new BigDecimal(firstSlabUntil), new BigDecimal("3")),
                        new TariffPlan.Slab(new BigDecimal(firstSlabUntil), null, new BigDecimal("5"))),
                List.of());
    }

    private static ServicePoint point(boolean solar) {
        var account = new AccountDirectory.Account(UUID.randomUUID(), UUID.randomUUID(), "PB-F-01", "Test",
                "RESIDENTIAL", "test@example.test", "9000000009", "ACTIVE", null);
        return new ServicePoint(UUID.randomUUID(), "MTR-F", "DOMESTIC", LOAD, solar, solar ? new BigDecimal("3") : null,
                "ACTIVE", UUID.randomUUID(), "Home", "1 Road", "Pune", "Maharashtra", "411001", "West", null, account);
    }
}
