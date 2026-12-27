package com.powerbill.billing.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import com.powerbill.common.RequestContext;
import com.powerbill.consumer.AccountDirectory;
import com.powerbill.consumer.AccountDirectory.ServicePoint;
import com.powerbill.metering.MeterUsage;
import com.powerbill.tariff.TariffPlan;
import com.powerbill.tariff.TariffPricing;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** Which meters a billing run skips, prices and reports, and what it asks the database for each of them. */
@ExtendWith(MockitoExtension.class)
class BillingRunRulesTests {
    private static final YearMonth MONTH = YearMonth.of(2026, 5);
    private static final RequestContext REQUEST = new RequestContext("test", "127.0.0.1", "junit");
    private static final BigDecimal TOTAL = new BigDecimal("120.00");

    @Mock BillingStore store;
    @Mock AccountDirectory accounts;
    @Mock MeterUsage usage;
    @Mock TariffPricing pricing;
    @Mock ApplicationEventPublisher events;
    @Mock PlatformTransactionManager transactions;

    private final UUID actor = UUID.randomUUID();
    private final ServicePoint billed = point("M-1");
    private final ServicePoint unbilled = point("M-2");
    private final ServicePoint withoutReadings = point("M-3");
    private final ServicePoint broken = point("M-4");
    private BillingService billing;

    @BeforeEach
    void setUp() {
        billing = new BillingService(store, accounts, usage, pricing, events, new TransactionTemplate(transactions),
                JsonMapper.builder().build(), new SimpleMeterRegistry());
        BigDecimal zero = BigDecimal.ZERO;
        lenient().when(pricing.applicablePlan(any(), any(), any())).thenReturn(new TariffPlan(UUID.randomUUID(), "TEST",
                1, "Test tariff", "RESIDENTIAL", MONTH.atDay(1), null, zero, zero, zero, zero, zero,
                TariffPlan.SolarPolicy.CARRY_FORWARD, zero, zero, 0, true, List.of(), List.of()));
        lenient().when(pricing.price(any(), any(), eq(false), any(), any())).thenReturn(new TariffPricing.Quote(TOTAL,
                zero, TOTAL, zero, zero, TOTAL, List.of(new TariffPricing.Line("SLAB", "Energy", TOTAL, BigDecimal.ONE,
                        TOTAL))));
        Instant start = MONTH.atDay(1).atStartOfDay(BillingService.INDIA).toInstant();
        var month = IntStream.range(0, 744).mapToObj(hour -> new MeterUsage.Reading(start.plusSeconds(3600L * hour),
                BigDecimal.ONE, zero, null, null, "SIMULATOR", "VALID")).toList();
        lenient().when(usage.intervalReadings(any(), any(), any())).thenReturn(month);
        lenient().when(usage.intervalReadings(eq(withoutReadings.meterId()), any(), any())).thenReturn(List.of());
        lenient().when(usage.intervalReadings(eq(broken.meterId()), any(), any()))
                .thenThrow(new IllegalStateException("telemetry offline"));
    }

    @Test
    void asksNothingAboutMetersThatAreAlreadyBilled() {
        var other = point("M-5");
        given(Set.of(billed.meterId(), other.meterId()), billed, other);

        var preview = billing.run(MONTH, true, null, actor, "BILLING_OFFICER", REQUEST);
        var run = run();

        assertThat(preview.preview()).isEmpty();
        assertThat(preview.errors()).isEmpty();
        assertThat(run.errors()).isEmpty();
        verifyFinished("COMPLETED", 2, 0, BigDecimal.ZERO);
        verify(store, times(2)).billedMeters(2026, 5); // once per run
        verify(store, never()).exists(any(), anyInt(), anyInt());
        verify(usage, never()).intervalReadings(any(), any(), any());
        verify(transactions, times(2)).getTransaction(any()); // only to start and to finish the run
    }

    @Test
    void countsBilledUnbilledAndFailingMetersAndReportsAPartialRun() {
        given(Set.of(billed.meterId()), billed, unbilled, withoutReadings, broken);

        var result = run();

        verifyFinished("PARTIAL", 4, 1, TOTAL);
        assertThat(result.totalBilledInr()).isEqualByComparingTo(TOTAL);
        assertThat(result.errors()).extracting(BillingService.RunError::meterSerial, BillingService.RunError::code)
                .containsExactly(tuple("M-3", "INSUFFICIENT_READINGS"), tuple("M-4", "UNEXPECTED"));
        verify(store).insert(any());
        verify(store, never()).exists(eq(billed.meterId()), anyInt(), anyInt());
    }

    @Test
    void anAlreadyBilledMeterKeepsARunWithOnlyFailuresPartial() {
        given(Set.of(billed.meterId()), billed, withoutReadings);
        run();
        verifyFinished("PARTIAL", 2, 0, BigDecimal.ZERO);
    }

    @Test
    void aRunWhereEveryMeterFailsIsFailed() {
        given(Set.of(), withoutReadings);
        run();
        verifyFinished("FAILED", 1, 0, BigDecimal.ZERO);
    }

    @Test
    void doesNotBillAMeterAgainWhenItsBillAppearsAfterTheRunStarted() {
        given(Set.of(), unbilled);
        // First the bill is there at the check before pricing, then only at the one just before the insert.
        when(store.exists(unbilled.meterId(), 2026, 5)).thenReturn(true).thenReturn(false, true);

        run();
        run();

        verify(store, times(3)).exists(unbilled.meterId(), 2026, 5);
        verify(store, never()).insert(any());
        verify(store, times(2)).finishRun(any(), eq("COMPLETED"), eq(1), eq(0), eq(BigDecimal.ZERO), eq("[]"));
    }

    private void given(Set<UUID> billedMeters, ServicePoint... points) {
        when(accounts.billableServicePoints()).thenReturn(List.of(points));
        when(store.billedMeters(2026, 5)).thenReturn(billedMeters);
    }

    private BillingService.RunResult run() {
        return billing.run(MONTH, false, UUID.randomUUID(), actor, "BILLING_OFFICER", REQUEST);
    }

    private void verifyFinished(String status, int processed, int generated, BigDecimal total) {
        verify(store).finishRun(any(), eq(status), eq(processed), eq(generated), eq(total), any());
    }

    private static ServicePoint point(String serial) {
        var account = new AccountDirectory.Account(UUID.randomUUID(), UUID.randomUUID(), "PB-" + serial, "Ananya",
                "RESIDENTIAL", "ananya@example.test", "9000000001", "ACTIVE", null);
        return new ServicePoint(UUID.randomUUID(), serial, "RESIDENTIAL", BigDecimal.ONE, false, null, "ACTIVE",
                UUID.randomUUID(), "Home", "1 Sample Road", "Pune", "Maharashtra", "411001", "Pune", null, account);
    }
}
