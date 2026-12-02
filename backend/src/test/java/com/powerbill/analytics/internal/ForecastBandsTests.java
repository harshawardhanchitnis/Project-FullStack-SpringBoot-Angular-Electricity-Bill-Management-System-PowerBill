package com.powerbill.analytics.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.Test;

/** The cycle band combines daily forecast errors as independent, rather than adding every day's P10 and P90. */
class ForecastBandsTests {

    @Test
    void combinesDailyQuantilesByRootSumOfSquares() {
        var bands = bands(day(1, "8", "10", "13"), day(2, "8", "10", "13"), day(3, "8", "10", "13"),
                day(4, "8", "10", "13"));
        var combined = bands.combinedPath();
        // Summing would give 32 to 52 around a median of 40; four independent days give 40 - 2*2 to 40 + 2*3.
        assertThat(combined.total("p50")).isEqualByComparingTo("40");
        assertThat(combined.total("p10").doubleValue()).isCloseTo(36.0, within(0.001));
        assertThat(combined.total("p90").doubleValue()).isCloseTo(46.0, within(0.001));
        assertThat(bands.total("p10")).isEqualByComparingTo("32");
    }

    @Test
    void keepsASingleDayAsItIsAndNeverGoesBelowZero() {
        var single = bands(day(1, "8", "10", "13")).combinedPath();
        assertThat(single.total("p10").doubleValue()).isCloseTo(8.0, within(0.001));
        assertThat(single.total("p90").doubleValue()).isCloseTo(13.0, within(0.001));
        var tiny = bands(day(1, "0", "0.1", "0.4"), day(2, "0", "5", "6")).combinedPath();
        assertThat(tiny.daily()).allSatisfy(day -> assertThat(day.p10().signum()).isNotNegative());
    }

    private static ForecastService.Bands bands(ForecastService.Day... days) {
        return new ForecastService.Bands(List.of(days), "test", null);
    }

    private static ForecastService.Day day(int day, String p10, String p50, String p90) {
        return new ForecastService.Day(LocalDate.of(2026, 12, day), new BigDecimal(p10), new BigDecimal(p50),
                new BigDecimal(p90));
    }
}
