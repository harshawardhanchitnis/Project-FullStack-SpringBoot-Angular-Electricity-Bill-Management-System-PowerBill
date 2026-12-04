package com.powerbill.analytics.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import com.powerbill.metering.MeterUsage;
import org.junit.jupiter.api.Test;

/** The cycle band comes from calibrated totals; the daily path used for pricing adds up to them. */
class ForecastBandsTests {

    @Test
    void stretchesTheDailyPathToTheCalibratedCycleTotals() {
        var bands = bands("34", "49", day(1, "8", "10", "13"), day(2, "9", "10", "11"), day(3, "8", "10", "13"),
                day(4, "9", "10", "11"));
        var path = bands.combinedPath();
        assertThat(path.total("p50")).isEqualByComparingTo("40");
        assertThat(path.total("p10").doubleValue()).isCloseTo(34.0, within(0.001));
        assertThat(path.total("p90").doubleValue()).isCloseTo(49.0, within(0.001));
        // Each day keeps its share of the band: the wider days take twice the offset of the narrower ones.
        assertThat(path.daily().get(0).p10().doubleValue()).isCloseTo(10 - 6 * 2 / 6.0, within(0.001));
        assertThat(path.daily().get(1).p10().doubleValue()).isCloseTo(10 - 6 * 1 / 6.0, within(0.001));
        assertThat(path.daily().get(0).p90().doubleValue()).isCloseTo(10 + 9 * 3 / 8.0, within(0.001));
    }

    @Test
    void spreadsTheBandEvenlyWhenTheDaysHaveNoWidthAndNeverGoesBelowZero() {
        var flat = bands("17", "23", day(1, "10", "10", "10"), day(2, "10", "10", "10")).combinedPath();
        assertThat(flat.daily()).allSatisfy(day -> {
            assertThat(day.p10().doubleValue()).isCloseTo(8.5, within(0.001));
            assertThat(day.p90().doubleValue()).isCloseTo(11.5, within(0.001));
        });
        var tiny = bands("0", "7", day(1, "0", "0.1", "0.4"), day(2, "0", "5", "6")).combinedPath();
        assertThat(tiny.daily()).allSatisfy(day -> assertThat(day.p10().signum()).isNotNegative());
    }

    @Test
    void runRateBandCountsTheSharedErrorOfTheMean() {
        var history = new ArrayList<MeterUsage.DailyUsage>();
        for (int index = 0; index < 14; index++) {
            history.add(new MeterUsage.DailyUsage(LocalDate.of(2026, 11, 1 + index),
                    new BigDecimal(index % 2 == 0 ? "9" : "11"), BigDecimal.ZERO, 96, 0));
        }
        var bands = ForecastService.runRate(history, LocalDate.of(2026, 11, 15), 10);
        // Mean 10, variance 1: 1.2816 * sqrt(10 + 10^2 / 14) = 5.306 either side of 100. Independent days would give
        // only 4.05, and adding every day's own band 12.8.
        assertThat(bands.total("p50")).isEqualByComparingTo("100");
        assertThat(bands.totalP10().doubleValue()).isCloseTo(94.694, within(0.01));
        assertThat(bands.totalP90().doubleValue()).isCloseTo(105.306, within(0.01));
    }

    private static ForecastService.Bands bands(String p10, String p90, ForecastService.Day... days) {
        return new ForecastService.Bands(List.of(days), "test", null, new BigDecimal(p10), new BigDecimal(p90));
    }

    private static ForecastService.Day day(int day, String p10, String p50, String p90) {
        return new ForecastService.Day(LocalDate.of(2026, 12, day), new BigDecimal(p10), new BigDecimal(p50),
                new BigDecimal(p90));
    }
}
