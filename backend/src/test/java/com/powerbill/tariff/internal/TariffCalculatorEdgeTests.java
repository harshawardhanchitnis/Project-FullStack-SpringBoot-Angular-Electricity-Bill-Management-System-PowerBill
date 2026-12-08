package com.powerbill.tariff.internal;

import static java.math.BigDecimal.ZERO;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.UUID;

import com.powerbill.tariff.TariffPlan;
import com.powerbill.tariff.TariffPlan.Slab;
import com.powerbill.tariff.TariffPlan.SolarPolicy;
import com.powerbill.tariff.TariffPlan.TimeWindow;
import com.powerbill.tariff.TariffPricing.Interval;
import org.junit.jupiter.api.Test;

/** Inputs the calculator refuses, and time windows that are not listed from midnight. */
class TariffCalculatorEdgeTests {
    private final TariffCalculator calculator = new TariffCalculator();

    @Test
    void refusesANegativeSanctionedLoad() {
        assertThatIllegalArgumentException().isThrownBy(() -> calculator.price(plan(), new BigDecimal("-1"), false,
                ZERO, List.of(reading(4, "1", "0"))));
    }

    @Test
    void refusesANegativeCarriedCredit() {
        assertThatIllegalArgumentException().isThrownBy(() -> calculator.price(plan(), ZERO, true,
                new BigDecimal("-0.5"), List.of(reading(4, "1", "0"))));
    }

    @Test
    void refusesNegativeImportOrExportInAnyInterval() {
        assertThatIllegalArgumentException().isThrownBy(() -> calculator.price(plan(), ZERO, false, ZERO,
                List.of(reading(4, "1", "0"), reading(5, "-1", "0"))));
        assertThatIllegalArgumentException().isThrownBy(() -> calculator.price(plan(), ZERO, true, ZERO,
                List.of(reading(4, "1", "-0.1"))));
    }

    @Test
    void findsTheWindowForAnHourWhenWindowsAreNotListedFromMidnight() {
        var original = plan();
        var reordered = new TariffPlan(original.id(), original.code(), 1, original.name(), "DOMESTIC",
                original.effectiveFrom(), null, ZERO, ZERO, ZERO, ZERO, ZERO, SolarPolicy.CARRY_FORWARD, ZERO, ZERO, 0,
                true, original.slabs(), List.of(new TimeWindow("EVENING_PEAK", 18, 24, new BigDecimal("1.5")),
                        new TimeWindow("NORMAL", 0, 18, BigDecimal.ONE)));

        var quote = calculator.price(reordered, ZERO, false, ZERO, List.of(reading(2, "10", "0"), reading(20, "10", "0")));

        // 10 units at 3 and 10 at 3 * 1.5.
        assertThat(quote.totalInr()).isEqualByComparingTo("75.00");
    }

    @Test
    void pricesAnEmptyMonthAsZeroEnergy() {
        var quote = calculator.price(plan(), ZERO, true, ZERO, List.of());

        assertThat(quote.importedKwh()).isEqualByComparingTo("0");
        assertThat(quote.totalInr()).isEqualByComparingTo("0");
    }

    private static Interval reading(int hour, String imported, String exported) {
        return new Interval(ZonedDateTime.of(2026, 1, 1, hour, 0, 0, 0, TariffCalculator.INDIA).toInstant(),
                new BigDecimal(imported), new BigDecimal(exported));
    }

    private static TariffPlan plan() {
        return new TariffPlan(UUID.randomUUID(), "DEMO", 1, "Tariff", "DOMESTIC", LocalDate.of(2020, 1, 1), null,
                ZERO, ZERO, ZERO, ZERO, ZERO, SolarPolicy.CARRY_FORWARD, ZERO, ZERO, 0, true,
                List.of(new Slab(ZERO, BigDecimal.valueOf(100), BigDecimal.valueOf(3)),
                        new Slab(BigDecimal.valueOf(100), null, BigDecimal.valueOf(5))),
                List.of(new TimeWindow("NORMAL", 0, 24, BigDecimal.ONE)));
    }
}
