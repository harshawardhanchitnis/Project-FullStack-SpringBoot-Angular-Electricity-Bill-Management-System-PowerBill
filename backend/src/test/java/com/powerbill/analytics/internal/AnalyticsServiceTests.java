package com.powerbill.analytics.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.function.Supplier;

import com.powerbill.billing.BillingEvents;
import com.powerbill.billing.BillingLedger;
import com.powerbill.billing.BillingStatistics;
import com.powerbill.consumer.AccountDirectory;
import com.powerbill.consumer.AccountDirectory.ServicePoint;
import com.powerbill.metering.AnomalyRegistry;
import com.powerbill.metering.MeterUsage;
import com.powerbill.payment.PaymentEvents;
import com.powerbill.support.SupportDirectory;
import com.powerbill.support.SupportEvents;
import com.powerbill.tariff.TariffPlan;
import com.powerbill.tariff.TariffPricing;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The consumer overview, the anonymous peer comparison, the executive dashboard with its regional table, slab
 * lookups and cache invalidation. Data sources and the cache are mocked; the cache always computes.
 */
class AnalyticsServiceTests {
    private static final LocalDate TODAY = LocalDate.of(2026, 6, 15);

    private final AccountDirectory accounts = mock(AccountDirectory.class);
    private final MeterUsage usage = mock(MeterUsage.class);
    private final BillingLedger billing = mock(BillingLedger.class);
    private final BillingStatistics statistics = mock(BillingStatistics.class);
    private final SupportDirectory support = mock(SupportDirectory.class);
    private final AnomalyRegistry anomalies = mock(AnomalyRegistry.class);
    private final TariffPricing pricing = mock(TariffPricing.class);
    private final JsonCache cache = mock(JsonCache.class);
    private final AnalyticsService analytics = new AnalyticsService(accounts, usage, billing, statistics, support,
            anomalies, pricing, cache, new PeerGroups(accounts, usage));
    private final AccountDirectory.Account account = new AccountDirectory.Account(UUID.randomUUID(), UUID.randomUUID(),
            "PB-ANA-01", "Priya Nair", "RESIDENTIAL", "priya@example.test", "9000000007", "ACTIVE",
            new BigDecimal("2500"));

    @BeforeEach
    void computeThroughTheCache() {
        when(cache.get(anyString(), any(), any(), any())).thenAnswer(call -> ((Supplier<?>) call.getArgument(3)).get());
    }

    // ----- Consumer overview -----

    @Test
    void theOverviewComparesTheCycleWithTheSameDaysLastMonthAndPlacesItInASlab() {
        var point = point(UUID.randomUUID(), "DOMESTIC", "4", false);
        stubOverview(point, dailyUsage(true));
        when(billing.recentBills(account.id(), 24)).thenReturn(List.of(header(point.meterId(), YearMonth.of(2026, 5)),
                header(UUID.randomUUID(), YearMonth.of(2026, 4))));

        var overview = analytics.overview(account, point, TODAY);

        assertThat(overview.cycle().month()).isEqualTo("2026-06");
        assertThat(overview.cycle().daysElapsed()).isEqualTo(14);
        assertThat(overview.cycle().importKwhToDate()).isEqualByComparingTo("168");
        assertThat(overview.cycle().exportKwhToDate()).isEqualByComparingTo("42");
        assertThat(overview.cycle().previousCycleSameDaysKwh()).isEqualByComparingTo("140");
        assertThat(overview.cycle().changePct()).isEqualByComparingTo("20.0");
        assertThat(overview.slab().index()).isEqualTo(2);
        assertThat(overview.slab().nextRatePerKwh()).isEqualByComparingTo("7");
        assertThat(overview.slab().kwhToNextSlab()).isEqualByComparingTo("132");
        assertThat(overview.monthly()).extracting(AnalyticsService.MonthPoint::month).containsExactly("2026-05", "2026-06");
        assertThat(overview.monthly().getFirst().billedInr()).isEqualByComparingTo("2400.00");
        assertThat(overview.monthly().get(1).billedInr()).isNull();
        assertThat(overview.daily()).hasSize(14);
        assertThat(overview.hourlyProfile()).extracting(AnalyticsService.HourPoint::window)
                .containsExactly("NORMAL", "PEAK");
        assertThat(overview.todShareKwh()).containsEntry("PEAK", new BigDecimal("6.00"))
                .containsEntry("NORMAL", new BigDecimal("2.00"));
        assertThat(overview.openAnomalies()).isEqualTo(2);
        assertThat(overview.openComplaints()).isEqualTo(1);
        assertThat(overview.meter().tariffName()).isEqualTo("Domestic LT");
        assertThat(overview.monthlyBudgetInr()).isEqualByComparingTo("2500");
        assertThat(overview.peers()).isNull();
        verify(billing, never()).openingCredit(any(), any());
    }

    @Test
    void theOverviewHasNoChangeWithoutLastMonthAndNetsSolarExportsAndCredit() {
        var point = point(UUID.randomUUID(), "DOMESTIC", "4", true);
        stubOverview(point, dailyUsage(false));
        when(billing.openingCredit(point.meterId(), YearMonth.of(2026, 6))).thenReturn(new BigDecimal("30"));

        var overview = analytics.overview(account, point, TODAY);

        assertThat(overview.cycle().changePct()).isNull();
        assertThat(overview.slab().currentKwh()).isEqualByComparingTo("96");
        assertThat(overview.slab().index()).isEqualTo(1);
        assertThat(overview.meter().solarNetMetering()).isTrue();
    }

    @Test
    void theOverviewCacheKeyCarriesTheAccountAndAreaGenerations() {
        var point = point(UUID.randomUUID(), "DOMESTIC", "4", false);
        when(cache.generation("consumer:" + account.id())).thenReturn(7L);
        when(cache.generation("consumer:area")).thenReturn(3L);
        doReturn(null).when(cache).get(anyString(), any(), any(), any());

        analytics.overview(account, point, TODAY);

        verify(cache).get(eq("consumer:" + point.meterId() + ":" + TODAY + ":7:3"), eq(Duration.ofSeconds(60)),
                eq(AnalyticsService.ConsumerOverview.class), any());
    }

    // ----- Peer comparison -----

    @Test
    void noPeerComparisonWithoutOwnUsage() {
        var point = point(UUID.randomUUID(), "DOMESTIC", "4", false);
        stubFourPeers(point);

        assertThat(analytics.peer(point, TODAY, BigDecimal.ZERO)).isNull();
        assertThat(analytics.peer(point, TODAY, new BigDecimal("0.0000"))).isNull();
        assertThat(analytics.peer(point, TODAY, BigDecimal.ONE)).isNotNull();
    }

    @Test
    void noPeerComparisonWithFewerThanFourSimilarMeters() {
        var point = point(UUID.randomUUID(), "DOMESTIC", "4", false);
        var similar = List.of(point(UUID.randomUUID(), "DOMESTIC", "3", false),
                point(UUID.randomUUID(), "DOMESTIC", "5", false), point(UUID.randomUUID(), "DOMESTIC", "2", false));
        var totals = new HashMap<UUID, MeterUsage.Totals>();
        totals.put(point.meterId(), totals("200"));
        similar.forEach(other -> totals.put(other.meterId(), totals("150")));
        var all = new ArrayList<>(similar);
        all.add(point);
        when(usage.totalsByMeter(TODAY.minusDays(30), TODAY)).thenReturn(totals);
        when(accounts.billableServicePoints()).thenReturn(all);

        assertThat(analytics.peer(point, TODAY, new BigDecimal("200"))).isNull();
    }

    @Test
    void thePeerComparisonUsesOnlyMetersOfTheSameTypeAndLoadBandWithUsage() {
        var point = point(UUID.randomUUID(), "DOMESTIC", "4", false);
        var peers = List.of(point(UUID.randomUUID(), "DOMESTIC", "1", false),
                point(UUID.randomUUID(), "DOMESTIC", "2", false), point(UUID.randomUUID(), "DOMESTIC", "3", false),
                point(UUID.randomUUID(), "DOMESTIC", "5", false));
        var commercial = point(UUID.randomUUID(), "COMMERCIAL", "4", false);
        var larger = point(UUID.randomUUID(), "DOMESTIC", "8", false);
        var idle = point(UUID.randomUUID(), "DOMESTIC", "4", false);
        var unmetered = point(UUID.randomUUID(), "DOMESTIC", "4", false);
        var totals = new HashMap<UUID, MeterUsage.Totals>();
        totals.put(point.meterId(), totals("250"));
        String[] kwh = {"100", "200", "300", "400"};
        for (int index = 0; index < peers.size(); index++) {
            totals.put(peers.get(index).meterId(), totals(kwh[index]));
        }
        totals.put(commercial.meterId(), totals("10"));
        totals.put(larger.meterId(), totals("10"));
        totals.put(idle.meterId(), totals("0"));
        var all = new ArrayList<>(peers);
        all.addAll(List.of(point, commercial, larger, idle, unmetered));
        when(usage.totalsByMeter(TODAY.minusDays(30), TODAY)).thenReturn(totals);
        when(accounts.billableServicePoints()).thenReturn(all);

        var peer = analytics.peer(point, TODAY, new BigDecimal("250"));

        assertThat(peer.group()).isEqualTo("Domestic · up to 5 kW");
        assertThat(peer.peers()).isEqualTo(4);
        assertThat(peer.medianKwh()).isEqualByComparingTo("250");
        assertThat(peer.p25Kwh()).isEqualByComparingTo("175");
        assertThat(peer.p75Kwh()).isEqualByComparingTo("325");
        assertThat(peer.differencePct()).isEqualByComparingTo("0.0");
        assertThat(peer.moreEfficientThanPct()).isEqualTo(50);
    }

    @Test
    void theOverviewComparesTheSameThirtyDaysItShows() {
        var point = point(UUID.randomUUID(), "DOMESTIC", "4", false);
        stubOverview(point, dailyUsage(true));
        stubFourPeers(point);

        // The window opens on May 16, so only the 14 June days at 12 kWh count.
        assertThat(analytics.overview(account, point, TODAY).peers().yourKwh()).isEqualByComparingTo("168");
    }

    @Test
    void thePeerComparisonMatchesAPlainRecalculationOnRandomGroups() {
        var random = new Random(42);
        String[] types = {"DOMESTIC", "COMMERCIAL"};
        String[] loads = {"3", "5", "8", "12"};
        int compared = 0;
        for (int round = 0; round < 300; round++) {
            var points = new ArrayList<ServicePoint>();
            var totals = new HashMap<UUID, MeterUsage.Totals>();
            int meters = 1 + random.nextInt(60);
            // A narrow range gives many equal totals and zeros; a wide one gives four decimals and few ties.
            boolean narrow = random.nextBoolean();
            for (int index = 0; index < meters; index++) {
                var point = point(new UUID(random.nextLong(), random.nextLong()), types[random.nextInt(types.length)],
                        loads[random.nextInt(loads.length)], false);
                points.add(point);
                if (random.nextInt(10) > 0) {
                    totals.put(point.meterId(), new MeterUsage.Totals(narrow ? BigDecimal.valueOf(random.nextInt(6))
                            : BigDecimal.valueOf(random.nextInt(9_000_000), 4), BigDecimal.ZERO));
                }
            }
            // A meter that is no longer billable still has usage, and is compared without being anyone's peer.
            var disconnected = point(new UUID(random.nextLong(), random.nextLong()), "DOMESTIC", "3", false);
            totals.put(disconnected.meterId(), totals("3"));
            var subject = analyticsWith(points, totals);
            var everyone = new ArrayList<>(points);
            everyone.add(disconnected);

            // Every meter takes its turn, so the lightest and the heaviest of each group are covered too.
            for (var point : everyone) {
                var own = totals.get(point.meterId());
                var expected = plainPeer(point, points, totals);
                assertThat(subject.peer(point, TODAY, own == null ? BigDecimal.ZERO : own.importKwh()))
                        .isEqualTo(expected);
                compared += expected == null ? 0 : 1;
            }
        }
        assertThat(compared).isGreaterThan(1000);
    }

    @Test
    void correctedOwnReadingsCountAtOnceAndTheOldTotalIsNotAPeer() {
        var point = point(UUID.randomUUID(), "DOMESTIC", "4", false);
        stubFourPeers(point);

        var before = analytics.peer(point, TODAY, new BigDecimal("250"));
        var after = analytics.peer(point, TODAY, new BigDecimal("350"));

        assertThat(before.moreEfficientThanPct()).isEqualTo(50);
        assertThat(after.yourKwh()).isEqualByComparingTo("350");
        assertThat(after.moreEfficientThanPct()).isEqualTo(25);
        assertThat(after.peers()).isEqualTo(4);
        assertThat(after.medianKwh()).isEqualTo(before.medianKwh());
        verify(usage, times(1)).totalsByMeter(any(), any());
    }

    @Test
    void metersAddedOrMovedAfterTheSnapshotAreComparedWithTheirCurrentGroup() {
        var point = point(UUID.randomUUID(), "DOMESTIC", "4", false);
        stubFourPeers(point);
        analytics.peer(point, TODAY, new BigDecimal("250"));

        var added = analytics.peer(point(UUID.randomUUID(), "DOMESTIC", "4", false), TODAY, BigDecimal.TEN);
        var moved = analytics.peer(point(point.meterId(), "DOMESTIC", "8", false), TODAY, new BigDecimal("250"));
        var retyped = analytics.peer(point(point.meterId(), "INDUSTRIAL", "4", false), TODAY, new BigDecimal("250"));

        assertThat(added.peers()).isEqualTo(5);
        assertThat(moved).isNull();
        assertThat(retyped).isNull();
    }

    @Test
    void loadBandsSplitAtFiveAndTenKilowatts() {
        assertThat(AnalyticsService.loadBand(new BigDecimal("5"))).isEqualTo("up to 5 kW");
        assertThat(AnalyticsService.loadBand(new BigDecimal("5.5"))).isEqualTo("5–10 kW");
        assertThat(AnalyticsService.loadBand(BigDecimal.TEN)).isEqualTo("5–10 kW");
        assertThat(AnalyticsService.loadBand(new BigDecimal("12"))).isEqualTo("over 10 kW");
    }

    @Test
    void percentilesInterpolateBetweenNeighbours() {
        var sorted = List.of(new BigDecimal("10"), new BigDecimal("20"), new BigDecimal("30"), new BigDecimal("40"));

        assertThat(AnalyticsService.percentile(sorted, 50)).isEqualByComparingTo("25");
        assertThat(AnalyticsService.percentile(sorted, 0)).isEqualByComparingTo("10");
        assertThat(AnalyticsService.percentile(sorted, 100)).isEqualByComparingTo("40");
    }

    // ----- Slabs -----

    @Test
    void theOpenTopSlabHasNoNextRateOrDistance() {
        var slab = AnalyticsService.slab(plan(), new BigDecimal("450"));

        assertThat(slab.index()).isEqualTo(3);
        assertThat(slab.nextRatePerKwh()).isNull();
        assertThat(slab.kwhToNextSlab()).isNull();
        assertThat(slab.slabs()).hasSize(3);
    }

    @Test
    void aTariffWithoutAnOpenSlabIsRefused() {
        var closed = new TariffPlan(UUID.randomUUID(), "T", 1, "Closed", "DOMESTIC", TODAY, null, BigDecimal.ONE,
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, TariffPlan.SolarPolicy.CARRY_FORWARD,
                BigDecimal.ZERO, BigDecimal.ZERO, 0, true,
                List.of(new TariffPlan.Slab(BigDecimal.ZERO, new BigDecimal("100"), BigDecimal.ONE)), List.of());

        assertThatThrownBy(() -> AnalyticsService.slab(closed, new BigDecimal("150")))
                .isInstanceOf(IllegalStateException.class).hasMessage("Tariff has no open slab");
    }

    // ----- Executive dashboard -----

    @Test
    void theExecutiveDashboardTotalsRevenueAndCountsConsumers() {
        var first = point(UUID.randomUUID(), "DOMESTIC", "4", false);
        var second = point(UUID.randomUUID(), "DOMESTIC", "6", false);
        when(statistics.revenueByMonth(12)).thenReturn(List.of(
                new BillingStatistics.MonthlyRevenue("2026-04", 10, new BigDecimal("1000"), new BigDecimal("800"),
                        new BigDecimal("300")),
                new BillingStatistics.MonthlyRevenue("2026-05", 10, new BigDecimal("1000"), new BigDecimal("900"),
                        new BigDecimal("300"))));
        when(statistics.aging()).thenReturn(List.of(new BillingStatistics.AgingBucket("0-30", 3, new BigDecimal("120")),
                new BillingStatistics.AgingBucket("31-60", 1, new BigDecimal("80"))));
        when(accounts.billableServicePoints()).thenReturn(List.of(first, second));

        var executive = analytics.executive();

        assertThat(executive.billedLast12Inr()).isEqualByComparingTo("2000");
        assertThat(executive.collectedLast12Inr()).isEqualByComparingTo("1700");
        assertThat(executive.collectionEfficiencyPct()).isEqualByComparingTo("85.0");
        assertThat(executive.outstandingInr()).isEqualByComparingTo("200");
        assertThat(executive.consumers()).isEqualTo(1);
        assertThat(executive.meters()).isEqualTo(2);
        assertThat(executive.regions()).hasSize(1);
        verify(cache).get(eq("executive"), eq(Duration.ofSeconds(90)), eq(AnalyticsService.Executive.class), any());
    }

    @Test
    void theExecutiveDashboardHasNoEfficiencyBeforeAnythingIsBilled() {
        when(statistics.revenueByMonth(12)).thenReturn(List.of());
        when(statistics.aging()).thenReturn(List.of());
        when(accounts.billableServicePoints()).thenReturn(List.of());

        var executive = analytics.executive();

        assertThat(executive.collectionEfficiencyPct()).isNull();
        assertThat(executive.regions()).isEmpty();
    }

    @Test
    void regionsCompareMeteredWithBilledEnergyForTheLastThreeCompleteMonths() {
        var punePeak = regionPoint("West", "Pune");
        var puneIdle = regionPoint("West", "Pune");
        var nagpur = regionPoint("Central", "Nagpur");
        var energy = new HashMap<UUID, MeterUsage.Totals>();
        energy.put(punePeak.meterId(), new MeterUsage.Totals(new BigDecimal("1200"), new BigDecimal("200")));
        energy.put(puneIdle.meterId(), new MeterUsage.Totals(new BigDecimal("50"), new BigDecimal("80")));
        when(usage.totalsByMeter(LocalDate.of(2026, 3, 1), LocalDate.of(2026, 6, 1))).thenReturn(energy);
        when(statistics.billingByMeter(YearMonth.of(2026, 3), YearMonth.of(2026, 5))).thenReturn(List.of(
                new BillingStatistics.MeterBilling(punePeak.meterId(), new BigDecimal("900"), new BigDecimal("6000"),
                        new BigDecimal("4500"), new BigDecimal("300"))));
        when(anomalies.openByMeter()).thenReturn(Map.of(puneIdle.meterId(), 2));

        var regions = analytics.regions(List.of(punePeak, nagpur, puneIdle), TODAY);

        assertThat(regions).extracting(AnalyticsService.Region::city).containsExactly("Nagpur", "Pune");
        var nagpurRegion = regions.getFirst();
        assertThat(nagpurRegion.lossProxyPct()).isNull();
        assertThat(nagpurRegion.collectionEfficiencyPct()).isNull();
        var pune = regions.get(1);
        assertThat(pune.meters()).isEqualTo(2);
        assertThat(pune.meteredKwh()).isEqualByComparingTo("1000");
        assertThat(pune.billedKwh()).isEqualByComparingTo("900");
        assertThat(pune.lossProxyPct()).isEqualByComparingTo("10.0");
        assertThat(pune.collectionEfficiencyPct()).isEqualByComparingTo("75.0");
        assertThat(pune.overdueInr()).isEqualByComparingTo("300");
        assertThat(pune.openAnomalies()).isEqualTo(2);
    }

    // ----- Cache invalidation -----

    @Test
    void billingAndPaymentEventsDropTheDashboardAndTheAccountsOverviews() {
        UUID accountId = UUID.randomUUID();

        analytics.on(new BillingEvents.BillIssued(UUID.randomUUID(), "INV-1", accountId, UUID.randomUUID(),
                "a@example.test", "2026-05", BigDecimal.TEN, TODAY));
        analytics.on(new BillingEvents.BillAdjusted(UUID.randomUUID(), "INV-1", accountId, "CN-1", "CREDIT",
                BigDecimal.ONE));
        analytics.on(new BillingEvents.BillOverdue(UUID.randomUUID(), "INV-1", accountId, UUID.randomUUID(), TODAY));
        analytics.on(new PaymentEvents.PaymentSucceeded(UUID.randomUUID(), "PAY-1", accountId, UUID.randomUUID(),
                BigDecimal.TEN, "UPI", List.of("INV-1"), Instant.parse("2026-06-15T05:00:00Z")));

        verify(cache, times(4)).evict("executive");
        verify(cache, times(4)).bump("consumer:" + accountId);
    }

    @Test
    void complaintUpdatesDropTheDashboardAndOnlyBumpAKnownAccount() {
        UUID accountId = UUID.randomUUID();

        analytics.on(new SupportEvents.ComplaintUpdated(UUID.randomUUID(), "TKT-1", accountId, UUID.randomUUID(),
                null, "OPEN", "Registered", true, false));
        analytics.on(new SupportEvents.ComplaintUpdated(UUID.randomUUID(), "TKT-2", null, null, null, "OPEN",
                "Registered", true, false));

        verify(cache, times(2)).evict("executive");
        verify(cache).bump("consumer:" + accountId);
        verify(cache, times(1)).bump(anyString());
    }

    @Test
    void outageChangesInvalidateEveryConsumerOverviewAtOnce() {
        analytics.on(new SupportEvents.OutageChanged(UUID.randomUUID(), "OUT-1", "Feeder trip", "UNPLANNED",
                "INVESTIGATING", List.of("411001"), null, true));

        verify(cache).bump("consumer:area");
        verify(cache, never()).evict(anyString());
    }

    // ----- Helpers -----

    /** Four peers at 100 to 400 kWh, with the meter itself at 250 kWh. */
    private void stubFourPeers(ServicePoint point) {
        var points = new ArrayList<>(List.of(point));
        var totals = new HashMap<>(Map.of(point.meterId(), totals("250")));
        for (String kwh : List.of("100", "200", "300", "400")) {
            var peer = point(UUID.randomUUID(), "DOMESTIC", "3", false);
            points.add(peer);
            totals.put(peer.meterId(), totals(kwh));
        }
        when(usage.totalsByMeter(TODAY.minusDays(30), TODAY)).thenReturn(totals);
        when(accounts.billableServicePoints()).thenReturn(points);
    }

    private AnalyticsService analyticsWith(List<ServicePoint> points, Map<UUID, MeterUsage.Totals> totals) {
        when(usage.totalsByMeter(TODAY.minusDays(30), TODAY)).thenReturn(totals);
        when(accounts.billableServicePoints()).thenReturn(points);
        return new AnalyticsService(accounts, usage, billing, statistics, support, anomalies, pricing, cache,
                new PeerGroups(accounts, usage));
    }

    /** The comparison worked out from scratch for one meter: filter, sort and count without any sharing. */
    private static AnalyticsService.PeerBenchmark plainPeer(ServicePoint point, List<ServicePoint> points,
            Map<UUID, MeterUsage.Totals> totals) {
        var own = totals.get(point.meterId());
        if (own == null || own.importKwh().signum() == 0) {
            return null;
        }
        String band = AnalyticsService.loadBand(point.sanctionedLoadKw());
        var peers = points.stream().filter(other -> !other.meterId().equals(point.meterId())
                        && other.connectionType().equals(point.connectionType())
                        && AnalyticsService.loadBand(other.sanctionedLoadKw()).equals(band))
                .map(other -> totals.get(other.meterId())).filter(item -> item != null && item.importKwh().signum() > 0)
                .map(MeterUsage.Totals::importKwh).sorted().toList();
        if (peers.size() < 4) {
            return null;
        }
        BigDecimal median = AnalyticsService.percentile(peers, 50);
        long heavier = peers.stream().filter(kwh -> kwh.compareTo(own.importKwh()) > 0).count();
        String type = point.connectionType().equals("DOMESTIC") ? "Domestic" : "Commercial";
        return new AnalyticsService.PeerBenchmark(type + " · " + band, peers.size(),
                AnalyticsService.scale(own.importKwh()), AnalyticsService.scale(median),
                AnalyticsService.scale(AnalyticsService.percentile(peers, 25)),
                AnalyticsService.scale(AnalyticsService.percentile(peers, 75)),
                own.importKwh().subtract(median).multiply(BigDecimal.valueOf(100)).divide(median, 1, RoundingMode.HALF_UP),
                (int) Math.round(heavier * 100.0 / peers.size()));
    }

    private void stubOverview(ServicePoint point, List<MeterUsage.DailyUsage> daily) {
        when(usage.dailyUsage(point.meterId(), LocalDate.of(2025, 7, 1), TODAY)).thenReturn(daily);
        when(pricing.applicablePlan(point.tariffPlanId(), point.connectionType(), LocalDate.of(2026, 6, 1)))
                .thenReturn(plan());
        when(usage.hourlyProfile(point.meterId(), TODAY.minusDays(30), TODAY)).thenReturn(List.of(
                new MeterUsage.HourlyUsage(3, new BigDecimal("2"), BigDecimal.ZERO),
                new MeterUsage.HourlyUsage(19, new BigDecimal("6"), BigDecimal.ZERO)));
        when(accounts.pincodes(account.id())).thenReturn(List.of("411001"));
        when(support.activeOutages(List.of("411001"))).thenReturn(List.of());
        when(support.openComplaints(account.id())).thenReturn(1);
        when(billing.receivables(account.id())).thenReturn(new BillingLedger.Receivables(1, 0,
                new BigDecimal("2400.00"), BigDecimal.ZERO, LocalDate.of(2026, 6, 20)));
        when(anomalies.forMeter(point.meterId(), 3)).thenReturn(List.of(anomaly("OPEN"), anomaly("INVESTIGATING"),
                anomaly("CONFIRMED_FAULT")));
        when(usage.totalsByMeter(TODAY.minusDays(30), TODAY)).thenReturn(Map.of());
    }

    /** June 1-14 at 12 kWh imported and 3 exported a day, optionally May 1-14 at 10 kWh imported. */
    private static List<MeterUsage.DailyUsage> dailyUsage(boolean withMay) {
        var days = new ArrayList<MeterUsage.DailyUsage>();
        if (withMay) {
            for (int day = 1; day <= 14; day++) {
                days.add(new MeterUsage.DailyUsage(LocalDate.of(2026, 5, day), BigDecimal.TEN, new BigDecimal("2"),
                        96, 0));
            }
        }
        for (int day = 1; day <= 14; day++) {
            days.add(new MeterUsage.DailyUsage(LocalDate.of(2026, 6, day), new BigDecimal("12"), new BigDecimal("3"),
                    96, 0));
        }
        return days;
    }

    private static TariffPlan plan() {
        return new TariffPlan(UUID.randomUUID(), "DOM-LT", 1, "Domestic LT", "DOMESTIC", LocalDate.of(2026, 1, 1),
                null, new BigDecimal("40"), new BigDecimal("0.20"), new BigDecimal("16"), BigDecimal.ZERO,
                new BigDecimal("3"), TariffPlan.SolarPolicy.CARRY_FORWARD, new BigDecimal("0.05"),
                new BigDecimal("10"), 3, true,
                List.of(new TariffPlan.Slab(BigDecimal.ZERO, new BigDecimal("100"), new BigDecimal("3")),
                        new TariffPlan.Slab(new BigDecimal("100"), new BigDecimal("300"), new BigDecimal("5")),
                        new TariffPlan.Slab(new BigDecimal("300"), null, new BigDecimal("7"))),
                List.of(new TariffPlan.TimeWindow("PEAK", 18, 22, new BigDecimal("1.2"))));
    }

    private ServicePoint point(UUID meterId, String connectionType, String loadKw, boolean solar) {
        return new ServicePoint(meterId, "MTR-" + meterId.toString().substring(0, 4), connectionType,
                new BigDecimal(loadKw), solar, solar ? new BigDecimal("3") : null, "ACTIVE", UUID.randomUUID(), "Home",
                "1 Road", "Pune", "Maharashtra", "411001", "West", null, account);
    }

    private ServicePoint regionPoint(String region, String city) {
        var owner = new AccountDirectory.Account(UUID.randomUUID(), UUID.randomUUID(), "PB-R", "Owner", "RESIDENTIAL",
                "owner@example.test", "9000000008", "ACTIVE", null);
        return new ServicePoint(UUID.randomUUID(), "MTR-R", "DOMESTIC", new BigDecimal("4"), false, null, "ACTIVE",
                UUID.randomUUID(), "Home", "1 Road", city, "Maharashtra", "411001", region, null, owner);
    }

    private BillingLedger.BillHeader header(UUID meterId, YearMonth period) {
        return new BillingLedger.BillHeader(UUID.randomUUID(), "INV-" + period, account.id(), meterId, period,
                new BigDecimal("300"), BigDecimal.ZERO, new BigDecimal("2400.00"), BigDecimal.ZERO, "PAID",
                period.plusMonths(1).atDay(15), BigDecimal.ZERO);
    }

    private static MeterUsage.Totals totals(String importKwh) {
        return new MeterUsage.Totals(new BigDecimal(importKwh), BigDecimal.ZERO);
    }

    private static AnomalyRegistry.Summary anomaly(String status) {
        var at = OffsetDateTime.parse("2026-06-10T00:00:00Z");
        return new AnomalyRegistry.Summary(UUID.randomUUID(), "SPIKE", "HIGH", BigDecimal.ONE, status, at,
                at.plusHours(6), "[]");
    }
}
