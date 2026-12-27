package com.powerbill.analytics.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.powerbill.consumer.AccountDirectory;
import com.powerbill.metering.MeterUsage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.dao.QueryTimeoutException;

/** How the shared peer snapshot is loaded, reused, renewed and recovered after a failure. The clock is manual. */
@Timeout(30)
class PeerGroupsTests {
    private static final LocalDate TODAY = LocalDate.of(2026, 6, 15);

    private final AccountDirectory accounts = mock(AccountDirectory.class);
    private final MeterUsage usage = mock(MeterUsage.class);
    // Starts just below the overflow, which System.nanoTime() is allowed to cross.
    private final AtomicLong nanos = new AtomicLong(Long.MAX_VALUE - 1);
    private final PeerGroups groups = new PeerGroups(accounts, usage, nanos::get);
    private final UUID meterId = UUID.randomUUID();

    @BeforeEach
    void oneBillableMeter() {
        when(accounts.billableServicePoints()).thenReturn(List.of(new AccountDirectory.ServicePoint(meterId, "MTR-1",
                "DOMESTIC", new BigDecimal("4"), false, null, "ACTIVE", UUID.randomUUID(), "Home", "1 Road", "Pune",
                "Maharashtra", "411001", "West", null, null)));
    }

    @Test
    void manyConcurrentCallersShareOneLoad() throws Exception {
        var release = new CountDownLatch(1);
        when(usage.totalsByMeter(any(), any())).thenAnswer(call -> {
            release.await();
            return totals("12.3456");
        });

        var callers = start(40, this::peers);
        awaitWaiting(callers);
        release.countDown();

        for (var caller : callers) {
            assertThat(caller.result().get()).containsExactly(new BigDecimal("12.3456"));
        }
        verify(usage, times(1)).totalsByMeter(TODAY.minusDays(30), TODAY);
        verify(accounts, times(1)).billableServicePoints();
    }

    @Test
    void aFailedLoadReachesEveryWaiterAndTheNextCallLoadsAgain() throws Exception {
        var release = new CountDownLatch(1);
        var failure = new QueryTimeoutException("slow");
        when(usage.totalsByMeter(any(), any())).thenAnswer(call -> {
            release.await();
            throw failure;
        }).thenReturn(totals("7"));

        var callers = start(8, this::peers);
        awaitWaiting(callers);
        release.countDown();

        for (var caller : callers) {
            assertThatThrownBy(() -> caller.result().get()).hasCause(failure);
        }
        verify(usage, times(1)).totalsByMeter(any(), any());
        assertThat(peers()).hasSize(1);
        verify(usage, times(2)).totalsByMeter(any(), any());
    }

    @Test
    void anErrorDuringTheLoadIsNotKeptEither() {
        when(usage.totalsByMeter(any(), any())).thenThrow(new OutOfMemoryError("test")).thenReturn(totals("7"));

        assertThatThrownBy(this::peers).isInstanceOf(OutOfMemoryError.class);
        assertThat(peers()).hasSize(1);
    }

    @Test
    void theSnapshotIsReusedForFiveMinutesAndThenLoadedAgain() {
        when(usage.totalsByMeter(any(), any())).thenReturn(totals("7"), totals("9"));

        assertThat(peers().getFirst()).isEqualByComparingTo("7");
        nanos.addAndGet(PeerGroups.LIFE.toNanos() - 1);
        assertThat(peers().getFirst()).isEqualByComparingTo("7");
        nanos.addAndGet(1);
        assertThat(peers().getFirst()).isEqualByComparingTo("9");
        verify(usage, times(2)).totalsByMeter(any(), any());
    }

    @Test
    void aNewDayLoadsItsOwnWindowAtOnce() {
        LocalDate tomorrow = TODAY.plusDays(1);
        when(usage.totalsByMeter(TODAY.minusDays(30), TODAY)).thenReturn(totals("7"));
        when(usage.totalsByMeter(tomorrow.minusDays(30), tomorrow)).thenReturn(totals("9"));

        assertThat(peers().getFirst()).isEqualByComparingTo("7");
        assertThat(groups.peers(UUID.randomUUID(), "DOMESTIC", "up to 5 kW", tomorrow).getFirst())
                .isEqualByComparingTo("9");
        // A request that started just before midnight still gets its own day, without another load.
        assertThat(peers().getFirst()).isEqualByComparingTo("7");
        verify(usage, times(2)).totalsByMeter(any(), any());
    }

    private List<BigDecimal> peers() {
        return groups.peers(UUID.randomUUID(), "DOMESTIC", "up to 5 kW", TODAY);
    }

    private Map<UUID, MeterUsage.Totals> totals(String importKwh) {
        return Map.of(meterId, new MeterUsage.Totals(new BigDecimal(importKwh), BigDecimal.ZERO));
    }

    private record Caller(Thread thread, FutureTask<List<BigDecimal>> result) {}

    private static List<Caller> start(int count, Callable<List<BigDecimal>> call) {
        var callers = new ArrayList<Caller>();
        for (int index = 0; index < count; index++) {
            var result = new FutureTask<>(call);
            callers.add(new Caller(Thread.ofPlatform().daemon().start(result), result));
        }
        return callers;
    }

    /** Waits until every caller is parked: one inside the load, the others on its result. */
    private static void awaitWaiting(List<Caller> callers) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!callers.stream().allMatch(caller -> caller.thread().getState() == Thread.State.WAITING)) {
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(5);
        }
    }
}
