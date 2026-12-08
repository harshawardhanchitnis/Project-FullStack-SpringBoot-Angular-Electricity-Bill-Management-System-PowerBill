# Operations bill list: offset paging against keyset paging

Measured on 8 December 2026 in a throwaway TimescaleDB container (the image pinned in `docker-compose.yml`), with
migrations V1 to V9 applied and 600,000 synthetic bills: 50,000 meters times 12 months, each month's bills issued
within one hour. The queries are the ones `BillingStore` sends with every filter unset. Timings come from
`EXPLAIN (ANALYZE, BUFFERS)` on a shared desktop, so treat them as orders of magnitude.

| Query | Before V10 (no keyset index) | After V10 (`bills_period_keyset_idx`) |
| --- | --- | --- |
| Offset page 25,001 (`LIMIT 20 OFFSET 500000`), the old API | 1,754 ms: parallel sequential scan, external merge sort spilling 123 MB to disk | 1,947 ms: index scan, but it still reads and discards 500,000 rows |
| `count(*)` for the old API's total | 29 ms | 31 ms |
| Keyset, first page (`LIMIT 21`) | 664 ms: sequential scan and top-N sort | 0.35 ms: index scan, 68 buffers |
| Keyset, page after row 500,000 | 197 ms: sequential scan, row filter, top-N sort | 0.20 ms: index range scan, 108 buffers |

Offset paging gets slower the further you page, because the database must produce and throw away every earlier
row; here it also runs the debit-note subquery for each skipped row. With the index, a keyset page costs the same
anywhere in the list, because the position becomes the start of an index range.

## Plans for the deepest page

Before, offset:

```text
Limit (actual time=1740.671..1752.062 rows=20)
  ->  Nested Loop (actual rows=500020)
        ->  Gather Merge (actual rows=500020)
              ->  Sort  Sort Key: billing_year DESC, billing_month DESC, issued_at DESC, id
                    Sort Method: external merge  Disk: 30392kB (plus three workers)
                    ->  Parallel Seq Scan on bills b (actual rows=150000 loops=4)
Execution Time: 1754.455 ms
```

Before, keyset (no index to start from):

```text
Limit (actual time=192.779..196.629 rows=21)
  ->  Sort  Sort Method: top-N heapsort
        ->  Gather
              ->  Parallel Seq Scan on bills b
                    Filter: (ROW(billing_year, billing_month, issued_at, id) < ROW(2025, 2, '2025-03-01 00:59:59+00', 'df79887f-...'))
                    Rows Removed by Filter: 125000 (per worker)
Execution Time: 196.855 ms
```

After, keyset:

```text
Limit (actual time=0.051..0.104 rows=21)
  ->  Nested Loop
        ->  Index Scan using bills_period_keyset_idx on bills b (actual rows=21)
              Index Cond: (ROW(billing_year, billing_month, issued_at, id) < ROW(2025, 2, '2025-03-01 00:59:59+00', 'df79887f-...'))
        ->  Index Scan using tariff_plans_pkey on tariff_plans t
Execution Time: 0.203 ms
```

## Meter readings

The audit also named meter readings. They are not paged with offsets: every readings endpoint takes a time window
(at most 370 days for customers and seven days for staff) and reads it from the `meter_readings` hypertable by meter
and time, so there was no offset or count to remove.
