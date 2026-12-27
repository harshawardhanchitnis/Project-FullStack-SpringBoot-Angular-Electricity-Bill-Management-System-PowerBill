package com.powerbill.analytics.internal;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

import com.powerbill.consumer.AccountDirectory;
import com.powerbill.metering.MeterUsage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The last 30 days' import of every billable meter in use, grouped by connection type and load band. Loading it reads
 * all meters, so one snapshot per day is kept in memory and shared by every customer's comparison.
 */
@Component
class PeerGroups {
    /** The window covers complete days, so only corrected readings and meter changes wait for the next snapshot. */
    static final Duration LIFE = Duration.ofMinutes(5);
    /** Readings are stored with four decimals, so a total fits a long exactly. */
    private static final int DECIMALS = 4;
    private final AccountDirectory accounts;
    private final MeterUsage usage;
    private final LongSupplier nanoTime;
    private final ConcurrentHashMap<LocalDate, Snapshot> snapshots = new ConcurrentHashMap<>();

    @Autowired
    PeerGroups(AccountDirectory accounts, MeterUsage usage) {
        this(accounts, usage, System::nanoTime);
    }

    PeerGroups(AccountDirectory accounts, MeterUsage usage, LongSupplier nanoTime) {
        this.accounts = accounts;
        this.usage = usage;
        this.nanoTime = nanoTime;
    }

    /** Totals of the other meters in a group, in ascending order. The meter itself need not be in the group. */
    List<BigDecimal> peers(UUID meterId, String connectionType, String loadBand, LocalDate today) {
        var group = groups(today).get(new Key(connectionType, loadBand));
        return group == null ? List.of() : group.without(meterId);
    }

    private Map<Key, Group> groups(LocalDate today) {
        long now = nanoTime.getAsLong();
        var current = snapshots.get(today);
        if (current == null || current.expired(now)) {
            // Single flight: whoever installs the new snapshot loads it, and everyone else waits for that load.
            var mine = new Snapshot(now, new CompletableFuture<>());
            current = snapshots.compute(today, (day, other) -> other == null || other.expired(now) ? mine : other);
            if (current == mine) {
                return load(today, mine);
            }
        }
        try {
            return current.groups().join();
        } catch (CompletionException error) {
            throw error.getCause() instanceof RuntimeException cause ? cause : error;
        }
    }

    private Map<Key, Group> load(LocalDate today, Snapshot mine) {
        try {
            snapshots.values().removeIf(other -> other.expired(mine.startedAt()));
            var groups = read(today);
            mine.groups().complete(groups);
            return groups;
        } catch (Throwable error) {
            // Forget the failure before waking the waiters, so that the next request loads again.
            snapshots.remove(today, mine);
            mine.groups().completeExceptionally(error);
            throw error;
        }
    }

    private Map<Key, Group> read(LocalDate today) {
        var totals = usage.totalsByMeter(today.minusDays(30), today);
        var members = new HashMap<Key, List<Member>>();
        for (var point : accounts.billableServicePoints()) {
            var total = totals.get(point.meterId());
            if (total != null && total.importKwh().signum() > 0) {
                members.computeIfAbsent(new Key(point.connectionType(), AnalyticsService.loadBand(point.sanctionedLoadKw())),
                        key -> new ArrayList<>()).add(new Member(point.meterId(),
                                total.importKwh().movePointRight(DECIMALS).longValueExact()));
            }
        }
        var groups = new HashMap<Key, Group>();
        members.forEach((key, list) -> groups.put(key, Group.of(list)));
        return groups;
    }

    private record Key(String connectionType, String loadBand) {}

    private record Member(UUID meterId, long units) {}

    private record Snapshot(long startedAt, CompletableFuture<Map<Key, Group>> groups) {
        boolean expired(long now) {
            return now - startedAt >= LIFE.toNanos();
        }
    }

    /** Totals twice, by meter ID and in ascending order: about 50 bytes a meter, or 10 MB for 200,000 meters. */
    private record Group(UUID[] meterIds, long[] units, long[] ascending) {
        static Group of(List<Member> members) {
            members.sort(Comparator.comparing(Member::meterId));
            long[] units = members.stream().mapToLong(Member::units).toArray();
            long[] ascending = units.clone();
            Arrays.sort(ascending);
            return new Group(members.stream().map(Member::meterId).toArray(UUID[]::new), units, ascending);
        }

        /** A view that skips one entry equal to the meter's own total, so nothing is copied or sorted again. */
        List<BigDecimal> without(UUID meterId) {
            int own = Arrays.binarySearch(meterIds, meterId);
            int skipped = own < 0 ? ascending.length : Arrays.binarySearch(ascending, units[own]);
            int size = own < 0 ? ascending.length : ascending.length - 1;
            return new AbstractList<>() {
                @Override
                public BigDecimal get(int index) {
                    return BigDecimal.valueOf(ascending[index < skipped ? index : index + 1], DECIMALS);
                }

                @Override
                public int size() {
                    return size;
                }
            };
        }
    }
}
