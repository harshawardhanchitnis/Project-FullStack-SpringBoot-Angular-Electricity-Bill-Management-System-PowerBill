# GridIQ architecture

GridIQ is a modular monolith for transactions plus a separate Python service for analytics. The Core API owns every
financial record and the public API. The ML service is stateless: the Core API sends it the data it needs and stores
the results. A single Angular application talks to the Core API through Nginx on the same origin.

```mermaid
flowchart LR
    subgraph Edge
        Nginx[Nginx: SPA, CSP headers, /api/v1 proxy, unbuffered SSE]
    end
    subgraph Core[Spring Boot 4 · Spring Modulith 2]
        identity --> audit
        consumer --> identity
        metering --> consumer
        tariff --> metering
        billing --> tariff
        billing --> metering
        payment --> billing
        support --> billing
        notification --> payment
        notification --> support
        analytics --> billing
        analytics --> support
    end
    Nginx --> Core
    Core --> PG[(PostgreSQL 17 + TimescaleDB)]
    Core --> Redis[(Redis: cache, rate limits, revocations)]
    Core --> Mailpit
    analytics -->|X-Internal-Api-Key| ML[FastAPI: forecast, anomalies, Energy Explainer]
```

## Modules

Each module exposes a small public API (interfaces, records and events) in its root package and keeps controllers,
stores and services in `internal`. `ModularityTests` verifies the declared dependencies on every build.

| Module | Owns | Public API |
| --- | --- | --- |
| identity | Users, Argon2id passwords, JWT access tokens, rotating refresh cookies, staff RBAC | `CustomerIdentity`, `StaffDirectory`, `UserDirectory` |
| consumer | Accounts, premises, meters, status changes | `MeterDirectory`, `AccountDirectory` |
| metering | Hourly readings, VEE, imports and exports, AMI simulator, anomaly register | `MeterUsage`, `AnomalyRegistry`, `MeteringEvents` |
| tariff | Versioned plans and the pricing engine | `TariffPricing`, `TariffPlan` |
| billing | Invoices, line items, notes, late fees, billing runs, the receivable ledger | `BillingLedger`, `BillingStatistics`, `BillingEvents` |
| payment | Checkout, idempotency, sandbox gateway, webhooks, receipts | `PaymentEvents` |
| support | Complaints, SLA sweeps, comments, CSAT, outages | `SupportDirectory`, `SupportEvents` |
| notification | In-app notifications, SSE streams, email | event listeners only |
| analytics | Dashboards, forecasts, ML client, Energy Explainer context, anomaly scans, budget alerts | `AnalyticsEvents` |
| audit | Append-only audit log | `AuditAction` event |

Cross-module side effects travel as events. Audit entries and notifications use `@ApplicationModuleListener`, so they
run after the business transaction commits and are recorded in the JDBC event publication registry.

## Persistence

Flyway owns the schema. The notification module uses Spring Data JPA; every other module uses `JdbcClient` and records.
The split is deliberate.

**Notification (JPA).** The `Notification` entity maps the `notifications` table, which only this module uses, and
`NotificationRepository` holds its queries: the inbox (JPQL with a `Limit`), the unread count (a derived query), and
read-all (a bulk JPQL update). Marking one notification read loads the entity and changes it, and dirty checking
writes the update. Transactions are declared on the `NotificationInbox` service, which joins an event listener's own
transaction. Hibernate checks the mapping against the Flyway schema at startup (`ddl-auto: validate`) and never
changes it, and `open-in-view` is off. The recipient is kept as a user ID, not
an association, because users belong to the identity module. The inserts stay native SQL: they use
`ON CONFLICT DO NOTHING` on `(user_id, dedupe_key)`, so an event delivered twice cannot create a second notification or
fail the listener's transaction on the unique constraint. An outage alert goes to every customer in the area, so it is
inserted and its unread counts are read in chunks of 1,000 users, each passed as one `uuid[]` parameter, in one
transaction. The table has no version column, so there is no `@Version`:
the only update sets the read flag to true, and concurrent requests cannot lose it.

**Everything else (JdbcClient).** Billing, payment, support and identity lock rows with `FOR UPDATE`, and several
modules use conditional updates and `UPDATE ... RETURNING`. Metering relies on TimescaleDB: hypertables, continuous
aggregates and `time_bucket`. Bulk work is one set-based statement, such as the AMI simulator's `INSERT ... SELECT`
over `generate_series` for a meter's hourly readings, and reports use `FILTER` aggregates and window functions.
Written as SQL, each of these stays visible in review, and records map rows with no lazy loading or persistence
context.

Both styles share one transaction. With JPA present, Spring Boot's transaction manager is a `JpaTransactionManager`,
which hands its JDBC connection to `JdbcClient` and `JdbcTemplate` on the same data source. `@Transactional` services,
`TransactionTemplate` and the Spring Modulith event publication registry therefore work as before.
`NotificationRepositoryTests` (`@DataJpaTest` on the TimescaleDB image) checks the queries, the dedupe insert and the
shared transaction.

## Key flows

**Billing.** A run takes each active meter, reads the month's validated hourly intervals (flagged hours are excluded,
at least 90% coverage is required), picks the tariff in force on the first day, carries the previous kWh solar credit
forward and prices the intervals. The bill, its line items and a journal are written in one transaction per meter, so
one failing meter does not stop the run. A unique `(meter, year, month)` constraint and the run's `Idempotency-Key`
make retries safe. A trigger rejects any change to an issued bill's amounts; corrections are credit or debit notes.

**Ledger.** Every financial event writes a journal of debits and credits. A deferred constraint trigger rejects any
journal that does not balance when the transaction commits. The customer statement is the running balance of the
receivable account.

**Payment.** Checkout locks the selected bills in a stable order, prices principal plus late fee on the server and
stores the allocation. A replay with the same `Idempotency-Key` returns the original payment; a different body is
rejected with HTTP 422. A bill with an open checkout cannot be checked out again. The gateway's webhook is verified with
HMAC-SHA256 and a five-minute timestamp window, recorded by event ID and processed under a row lock. Settlement
validates every bill before changing any of them, so a multi-bill payment settles completely or is marked failed for
refund. The built-in sandbox signs and posts its events through exactly this path.

**Forecasts.** The ML service predicts daily consumption bands for the rest of the cycle. The Core API spreads each
day over the meter's own hourly load shape and prices the result with the tariff engine, so time-of-day and slab
effects are exact. Model forecasts are cached in Redis per meter and day, concurrent requests share one model call,
and the Core API falls back to a 14-day run rate within eight seconds if the ML service is unavailable. Below that
cache, each ML worker process keeps the fitted models of recent meter histories in memory (least recently used first
out), keyed on the meter, the latest reading day, a digest of the history and the model settings. A request that
misses the Redis cache (from another Core API instance or after a restart) and reaches a worker that has fitted the
same history refits nothing; a request for another horizon refits only the backtest. Fit time and the hit and miss
counts are exported as `gridiq_ml_forecast_fit_*` metrics.

**Energy Explainer.** A rule-based question answerer, not an LLM application. The Core API assembles a read-only
context for the signed-in customer (recent bills with line items, receivables, tariff, forecast, time-of-day split,
complaints, outages and meter anomalies). The ML service matches the question to one of a fixed set of intents by
weighted keywords, fills that intent's answer template from the context, and cites the help guide it retrieved with
TF-IDF from six local markdown files. An optional LLM (Ollama, OpenAI or Gemini) may rephrase the answer; any
rephrasing that contains a number absent from the facts is discarded. The feature was called Energy Copilot until
December 2026; its API paths (`/ai/copilot/chat`, `/ml/v1/copilot/*`) and configuration keys (`COPILOT_PROVIDER`)
keep that name for compatibility.

## Decisions

| Decision | Reason |
| --- | --- |
| Modular monolith instead of microservices | Multi-bill payments, ledger journals and invoices need one ACID transaction. Spring Modulith keeps boundaries enforceable and lets modules be extracted later. |
| Separate Python ML service | scikit-learn and the LLM adapters belong in Python. The service holds no data and needs no database access. |
| JdbcClient over JPA entities, except for notifications | Financial queries, row locks and TimescaleDB functions are explicit SQL. Records map rows without lazy-loading surprises. The notification module uses Spring Data JPA (see Persistence). |
| TimescaleDB for readings | Hypertables and continuous aggregates keep daily and hour-of-day rollups fast as interval data grows. |
| Access token in memory, refresh token in an HttpOnly cookie | Nothing sensitive is stored in `localStorage`; refresh rotation detects token reuse and revokes the session family. |
| Fetch-based Server-Sent Events | The stream carries the bearer token in a header rather than a URL. Persisted notifications remain the source of truth after reconnects. Each user can hold five streams per instance. A tab whose stream is replaced by a newer one reconnects when the user returns to it, or after two to four minutes if it stays visible, so extra tabs do not keep closing each other's streams. |
| No inline styles | Components use Tailwind utilities only, so the CSP can keep `style-src 'self'`. |
| Auth state cached in Redis for 60 seconds | Every request checks the user's status, role and session version. The cache answers that without a PostgreSQL query and is evicted on any password, role, status or session change; if Redis fails, the check reads PostgreSQL. Redis misses evictions while it is away, so for 65 seconds after an instance starts, or its cache connection comes back, it checks PostgreSQL instead (two indexed lookups per request); every older entry has expired by then. If only one instance loses Redis, the others may accept a session it ended for up to 60 seconds, or until it reconnects and repeats the eviction. |
| Redis required for rate limits, not for startup | The Core API starts while Redis is down (readiness reports it as not ready). Rate-limited endpoints fail closed with 503 until Redis answers, and the token buckets reconnect by themselves; cached reads fall back to PostgreSQL. While the connection is down, commands are rejected at once instead of queued until the two-second timeout, and reconnecting is tried about once a second. |
| Scheduled jobs locked with ShedLock | Billing, overdue marking, auto-pay, checkout expiry, SLA sweeps, anomaly scans and budget alerts take a lock row in PostgreSQL, so each runs on one instance at a time when several Core API instances are deployed. Each lock is also held for a minimum time shorter than the job's interval (five minutes for the daily and monthly jobs, four for the five-minute sweeps), so a second instance firing the same tick a moment later skips it instead of running it again. SSE heartbeats stay per instance. |
| One scheduler thread per timed job | Spring Boot runs every `@Scheduled` method on one thread by default, so a budget watch or anomaly scan that takes hours would hold up SSE heartbeats, checkout expiry and SLA sweeps. `spring.task.scheduling.pool.size` equals the number of the application's timed jobs (9), and a test fails if a job is added without a thread. Spring never starts a job again while its previous run on that instance is still going, so no job can use two threads. The budget watch does nothing on days 1 to 4 of a month, when projections are too noisy to alert on. |
| Cycle forecast band calibrated by backtest | Daily quantiles do not add up to a band for the cycle total. The ML service backtests the same model from 26 weekly origins over the meter's last six months and sets P10 and P90 at the median total plus or minus 1.2816 times the root-mean-square of the backtest's total errors, so errors that persist across days, and any bias, are measured rather than assumed. On 3,600 synthetic forecasts not used to choose the method (independent and AR(1) noise, 160 or 400 days of history, 10 to 29 days ahead) this covered the true total 78-98% of the time, against a nominal 80%: it errs wide when history is long and steady. Summing daily quantiles covered 42-97%, and treating days as independent 12-48%. The backtest replaces the old single 14-day holdout, so a forecast still takes about 1.5 seconds. |
| Only Nginx may set the client address | Nginx and the Core API share an `edge` network at fixed addresses. Tomcat honours `X-Forwarded-For` only from Nginx's address (`TRUSTED_PROXIES`), so a caller that reaches the API port another way cannot rotate the header to reset rate limits. The fixed backend address also lets Nginx resolve its upstream once at start-up, with no runtime DNS resolver. |
| Per-user AI rate limits with Bucket4j | Energy Explainer chat, ticket triage and forecasts use token buckets in Redis updated with compare-and-swap, so concurrent requests cannot exceed the limit, and every Core API instance shares the same budget. |
| Versioned cache keys instead of key scans | Dashboard caches embed per-account and per-area generation counters. Payments, adjustments and outages bump the counter, so stale entries are never read and nothing has to scan Redis. |
| Peer groups shared in memory | Comparing a customer with similar meters needs every meter's 30-day total. Each Core API instance loads those once, keeps them for up to five minutes and lets concurrent requests share one load, so a dashboard reads only its own meter. The customer's own total comes from the same readings as the rest of the page; a correction to another meter's readings, or a change of its load or type, reaches the group within five minutes. The snapshot takes about 50 bytes a meter (10 MB for 200,000). |

## Differences from the implementation brief

The project followed the GridIQ implementation brief and roadmap. Where the result differs, it is listed here with
the reason, so reviewers can tell a deliberate choice from an omission.

| Brief | Built | Reason |
| --- | --- | --- |
| PrimeNG components | Tailwind CSS v4 with GridIQ's own components: a dialog and side drawer with a focus trap, pager, KPI card, status badge, empty state, error banner and toasts | PrimeNG and the Angular CDK inject inline styles, which the CSP (`style-src 'self'`) blocks. Keeping the CSP strict mattered more than the library. |
| LightGBM or XGBoost, and statsmodels | scikit-learn `HistGradientBoostingRegressor` with quantile loss (the same histogram gradient-boosting method) and an additive Holt-Winters model written in NumPy | Fewer native dependencies in the ML image. Forecasts meet the brief's accuracy gate (MAPE under 15% on the synthetic benchmark). |
| Spring Data JPA with `ddl-auto: validate` | Spring Data JPA with `ddl-auto: validate` in the notification module only; `JdbcClient` and records in every other module | See Persistence. Flyway owns the schema. |
| WebSocket (STOMP) or Server-Sent Events | Server-Sent Events | The brief allows either. See Decisions. |
| OpenTelemetry traces | A correlation ID (`X-Request-Id`) passed from Nginx through the Core API to the ML service, and included in logs and error responses | Distributed traces are not exported. Metrics are covered by Micrometer and the optional Prometheus and Grafana profile. |
| An energy copilot with pgvector or FAISS retrieval and model tool calling | The Energy Explainer: rule-based answer templates and TF-IDF retrieval over six local guides. The Core API assembles a read-only context of the customer's bills, forecast, tariff and anomalies, and the answer is built from it. | The knowledge base is small, and building answers from Core API data keeps every figure exact. An optional LLM rewrite is rejected if it introduces a number that is not in that data. Renamed from Energy Copilot, because no language model is needed to answer. |
| `ledger_entries.running_balance` | Double-entry journals (`ledger_journals` and `ledger_entries`) that must balance at commit; statements calculate the running balance when read | A stored running balance would need serialized writes per account and could drift from the journals. |
| An `AUTO_PAY` payment method with mandate execution | Customers turn auto-pay on or off (`PATCH /consumers/me/auto-pay`). Each issued bill on an enrolled account is paid with method `AUTO_PAY` (migration V7) through the gateway's signed webhook path, with an idempotency key derived from the bill. A daily 06:30 IST sweep, also run on demand with `POST /ops/payments/auto-pay/run`, pays bills that were open before enrolment. | There is no bank mandate registration (e-NACH or UPI AutoPay); the sandbox gateway approves the charge. |
| Stripe and Razorpay test-mode adapters | A `PaymentGateway` interface, chosen per webhook provider by `PaymentGateways`, with the HMAC-signed sandbox as its only implementation | Running without paid accounts or keys. A Stripe or Razorpay adapter would implement the same interface and webhook verification. |
| Outage statuses `INVESTIGATING` to `RESOLVED` | Adds `SCHEDULED` (migration V6), the starting status for planned maintenance | "Investigating" describes an unplanned fault, not scheduled work. |
| ML endpoints `/copilot/respond` (brief) or `/copilot/chat` (roadmap) | `/ml/v1/copilot/respond` and `/ml/v1/copilot/triage` | Follows the brief. Triage serves the support desk assistant. |
| `@defer` blocks for heavy charts | ECharts loaded through a dynamic import on the first chart render; the confirmation dialog uses `@defer` | Same effect: ECharts, the icon set and the dialog code stay out of the initial bundle (343 kB, 91 kB gzipped). |
| k6 load test with 100 virtual users and a mixed workload (roadmap) | `K6_PROFILE=mixed`: 100 virtual users on the customer read paths plus forecasts, Energy Explainer chat and the executive overview at fixed arrival rates (p95 of 9 ms, 0% errors over 29,323 requests; summary in `docs/load`); the default smoke profile uses 25 | Payments and ingestion are not in the load mix, because each payment is a real ledger write that would change the demo data. |
| Regional AT&C loss heatmap | A regional table on the executive overview: metered vs billed energy (a loss proxy), collection efficiency, overdue amounts and open anomalies for the last three billed months | The demo data has no feeder or distribution transformer topology, so technical losses cannot be separated; the proxy measures commercial and data-quality gaps. |

Built from the roadmap in the polish pass: an anonymous peer comparison on the customer dashboard (last 30 days
against meters of the same connection type and load band, shown only when at least four peers exist), the regional
loss-proxy table, a Kanban view of the support desk, a Ctrl+K / Cmd+K command palette with record search, CSV export
from tables, VEE tools for staff (interval inspection, estimation, audited revision, CSV and Green Button import and
the AMI simulator), a tariff draft editor and README screenshots. Not built: a map-based loss heatmap and a Lighthouse
accessibility audit. Interactive API docs are on at `/swagger-ui.html` and `/v3/api-docs` on the Core API in the dev
profile, and Nginx blocks both at the edge.

## Versions

| Component | Version |
| --- | --- |
| Java baseline and Maven Wrapper | Java 21 (verified on JDK 25) and Maven 3.9.16 |
| Spring Boot, Spring Modulith and Springdoc | 4.2.0, 2.2.0 and 3.2.1 |
| Flyway and Testcontainers | 12.11.0 and 2.0.5 |
| Hibernate ORM (notification module only) | 7.4.15 |
| OpenPDF and ZXing | 3.0.6 and 3.5.3 |
| Angular, Tailwind CSS and ECharts | 22.3, 4.3 and 6.1 |
| Python, FastAPI, scikit-learn and NumPy | 3.12+, 0.165.0, 1.9.0 and 2.4.2 |
| Storage | PostgreSQL 17 with TimescaleDB Community Edition 2.x and Redis 7.2 |

GridIQ source is MIT licensed. Continuous aggregates require TimescaleDB Community Edition, which is free for
self-hosting under the Timescale License. The Redis 7.2 series is BSD 3-Clause licensed.

## Known limits

- Live notifications fan out through Redis pub/sub (channel `gridiq:notifications`), so every Core API instance
  delivers them to its own SSE clients. Outage alerts are published in batches of 500. A message published while Redis is down is lost; the notification itself is
  persisted and appears on the next fetch.
- The ML service runs two Uvicorn workers. Prometheus metrics from the service reflect the worker that serves the scrape.
- Only the built-in sandbox gateway is implemented, and only the development profile enables it. With the
  production profile, checkout answers 503 until a Stripe or Razorpay adapter implements `PaymentGateway`.
- Auto-pay charges go through the sandbox gateway; no bank mandate is registered. A debit note on a paid bill is
  charged straight away, under a new idempotency key.
- A debit note reopens a paid bill with the bill's own status (`OVERDUE` once the original due date has passed), but
  late fees on the note accrue only from its own due date, one payment term after it is issued.
- Lists use offset pagination with a total count. That is fine at this data size; keyset pagination would be the next
  step for very large tables.
- The cycle band is calibrated on synthetic series and on each meter's own history; it has not been evaluated on a
  public smart-meter dataset. A meter with less than about four months of history gets the sum of its daily
  quantiles, which is wide unless errors persist strongly.
