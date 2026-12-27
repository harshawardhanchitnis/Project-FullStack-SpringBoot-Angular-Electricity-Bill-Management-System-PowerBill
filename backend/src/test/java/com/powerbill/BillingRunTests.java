package com.powerbill;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/** Billing runs against the real schema, in months of 2021 that hold no other bills or readings. */
class BillingRunTests extends IntegrationTestSupport {
    @Autowired TransactionTemplate transactions;

    @Test
    void checksOnlyTheMetersWithoutABillAndCountsThemAll() throws Exception {
        var fresh = meterWithReadings("billing-run@example.test", "9876500003", 3);
        var billed = db.sql("""
                SELECT m.id AS meter, p.consumer_account_id AS account, m.meter_serial AS serial FROM smart_meters m
                JOIN service_premises p ON p.id=m.premise_id WHERE m.meter_serial LIKE 'M-DEMO-%' AND m.status='ACTIVE'
                ORDER BY m.meter_serial LIMIT 2
                """).query(Meter.class).list();
        UUID template = template();
        copyBill(template, billed.get(0).account(), billed.get(0).meter(), 2021, 3);
        // A void bill also counts: a month is billed once, and corrections are notes.
        UUID voided = copyBill(template, billed.get(1).account(), billed.get(1).meter(), 2021, 3);
        db.sql("UPDATE bills SET status='VOID' WHERE id=?").param(voided).update();
        int billable = db.sql("""
                SELECT count(*) FROM smart_meters m JOIN service_premises p ON p.id=m.premise_id
                JOIN consumer_accounts a ON a.id=p.consumer_account_id
                WHERE m.status='ACTIVE' AND a.status<>'DISCONNECTED'
                """).query(Integer.class).single();

        var preview = run(3, true, billable - 2);
        assertThat(preview.path("preview")).hasSize(1);
        assertThat(preview.path("preview").get(0).path("meterSerial").asText()).isEqualTo(fresh.serial());
        assertThat(preview.path("errors")).hasSize(billable - 3);

        // The meter that gets a bill is checked again just before the insert.
        var first = run(3, false, billable - 2 + 1);
        assertThat(first.path("run").path("status").asText()).isEqualTo("PARTIAL");
        assertThat(first.path("run").path("metersProcessed").asInt()).isEqualTo(billable);
        assertThat(first.path("run").path("billsGenerated").asInt()).isEqualTo(1);
        assertThat(first.path("errors")).isEqualTo(preview.path("errors"));

        var second = run(3, false, billable - 3);
        assertThat(second.path("run").path("metersProcessed").asInt()).isEqualTo(billable);
        assertThat(second.path("run").path("billsGenerated").asInt()).isZero();
        assertThat(second.path("errors")).isEqualTo(preview.path("errors"));
        assertThat(bills(fresh.meter(), 3)).isEqualTo(1);
    }

    @Test
    void aBillCommittedDuringTheRunIsNotDuplicated() throws Exception {
        var meter = meterWithReadings("billing-race@example.test", "9876500004", 4);
        String billing = demoToken("billing");
        UUID template = template();
        // The other bill is uncommitted when the run reads the billed meters and checks this one, so only the unique
        // constraint can stop the second bill. The run's insert waits on it until this transaction commits.
        CompletableFuture<HttpResponse<String>> running = transactions.execute(status -> {
            copyBill(template, meter.account(), meter.meter(), 2021, 4);
            var request = CompletableFuture.supplyAsync(() -> post(4, false, billing, UUID.randomUUID().toString()));
            awaitBlockedInsert(request);
            return request;
        });

        var response = running.get();
        assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(200);
        assertThat(json(response).path("run").path("billsGenerated").asInt()).isZero();
        assertThat(json(response).path("errors")).anySatisfy(error -> {
            assertThat(error.path("meterSerial").asText()).isEqualTo(meter.serial());
            assertThat(error.path("code").asText()).isEqualTo("UNEXPECTED");
        });
        assertThat(bills(meter.meter(), 4)).isEqualTo(1);
    }

    /** Runs billing for a month of 2021 and checks how it looked for existing bills. */
    private JsonNode run(int month, boolean dryRun, int expectedChecks) throws Exception {
        String billing = demoToken("billing");
        String requestId = "billing-run-" + UUID.randomUUID();
        StatementRecorder.watch(requestId);
        var response = post(month, dryRun, billing, requestId);
        List<String> statements = StatementRecorder.stop(requestId);
        assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(200);
        assertThat(statements).filteredOn(sql -> sql.startsWith("SELECT meter_id FROM bills")).hasSize(1);
        assertThat(statements).filteredOn(sql -> sql.startsWith("SELECT EXISTS(SELECT 1 FROM bills"))
                .hasSize(expectedChecks);
        return json(response);
    }

    private HttpResponse<String> post(int month, boolean dryRun, String billing, String requestId) {
        try {
            return call("POST", "/ops/bills/runs", Map.of("year", 2021, "month", month, "dryRun", dryRun), billing,
                    null, Map.of("Idempotency-Key", UUID.randomUUID().toString(), "X-Request-Id", requestId));
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private void awaitBlockedInsert(CompletableFuture<?> request) {
        Instant deadline = Instant.now().plusSeconds(20);
        // pg_locks is read live; pg_stat_activity would repeat its first answer for the rest of this transaction.
        while (db.sql("SELECT count(*) FROM pg_locks WHERE NOT granted AND pg_backend_pid() = ANY(pg_blocking_pids(pid))")
                .query(Long.class).single() == 0) {
            assertThat(request.isDone()).withFailMessage("The run finished without waiting").isFalse();
            assertThat(Instant.now()).isBefore(deadline);
            try {
                Thread.sleep(50);
            } catch (InterruptedException interrupted) {
                throw new IllegalStateException(interrupted);
            }
        }
    }

    /** A new customer's meter with a full month of hourly readings, so it can be billed. */
    private Meter meterWithReadings(String email, String phone, int month) throws Exception {
        assertThat(registerFromNewClient(email, phone).statusCode()).isEqualTo(202);
        var meter = db.sql("""
                SELECT m.id AS meter, a.id AS account, m.meter_serial AS serial FROM smart_meters m
                JOIN service_premises p ON p.id=m.premise_id JOIN consumer_accounts a ON a.id=p.consumer_account_id
                JOIN users u ON u.id=a.user_id WHERE u.email=?
                """).param(email).query(Meter.class).single();
        db.sql("""
                INSERT INTO meter_readings(meter_id,recorded_at,import_kwh,export_kwh,reading_source,vee_status)
                SELECT :meter, t, 0.5, 0, 'SIMULATOR', 'VALID'
                FROM generate_series(make_timestamptz(2021,:month,1,0,0,0,'Asia/Kolkata'),
                    make_timestamptz(2021,:month+1,1,0,0,0,'Asia/Kolkata')-interval '1 hour', interval '1 hour') t
                """).param("meter", meter.meter()).param("month", month).update();
        return meter;
    }

    private UUID template() {
        return db.sql("SELECT id FROM bills WHERE status='PAID' ORDER BY issued_at,id LIMIT 1").query(UUID.class)
                .single();
    }

    private long bills(UUID meter, int month) {
        return db.sql("SELECT count(*) FROM bills WHERE meter_id=? AND billing_year=2021 AND billing_month=?")
                .params(meter, month).query(Long.class).single();
    }

    record Meter(UUID meter, UUID account, String serial) {}
}
