package com.powerbill;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

/** Imports of hourly readings through the API: what is stored and counted, and how many statements it takes. */
class ReadingImportTests extends IntegrationTestSupport {
    private static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");
    private static final int HOUR = 3600;
    private static String registeredMeter;

    @Test
    void importsManyReadingsWithAsFewStatementsAsOne() throws Exception {
        String meter = meter();
        Instant start = midnight(2011, 1, 1);
        assertCounts(post(meter, List.of(reading(start, 1))), 1, 0, 0); // warm-up

        var counts = new LinkedHashMap<Integer, Integer>();
        Instant next = start.plusSeconds(HOUR);
        for (int size : new int[] {1, 2000}) {
            var batch = readings(next, size);
            next = next.plusSeconds((long) size * HOUR);
            String requestId = "reading-import-" + size + "-" + UUID.randomUUID();
            StatementRecorder.watch(requestId);
            var response = post(meter, batch, requestId);
            var statements = StatementRecorder.stop(requestId);
            assertCounts(response, size, 0, 0);
            assertThat(statements.stream().filter(sql -> sql.contains("INTO meter_readings"))).hasSize(1);
            counts.put(size, statements.size());
        }
        assertThat(counts.get(2000)).isEqualTo(counts.get(1));
        assertThat(stored(meter, start, next)).isEqualTo(1 + 1 + 2000);
    }

    @Test
    void countsAndFlagsOnlyTheNewReadingsOfAMixedBatch() throws Exception {
        String meter = meter();
        Instant start = midnight(2012, 1, 1);
        assertCounts(post(meter, List.of(reading(start, 1.5), reading(start.plusSeconds(HOUR), 1.5))), 2, 0, 0);

        var batch = new ArrayList<Map<String, Object>>();
        batch.add(faulty(start, 300, null)); // already stored as valid: stays valid and is not flagged
        batch.add(reading(start.plusSeconds(HOUR), 9));
        batch.add(faulty(start.plusSeconds(2 * HOUR), 300, 0.5)); // two reasons, one anomaly
        batch.add(reading(start.plusSeconds(3 * HOUR), 2));
        batch.add(faulty(start.plusSeconds(4 * HOUR), null, 0.5));
        Collections.reverse(batch);
        String requestId = "reading-mixed-" + UUID.randomUUID();
        StatementRecorder.watch(requestId);
        var response = post(meter, batch, requestId);
        var statements = StatementRecorder.stop(requestId);
        assertCounts(response, 3, 2, 2);
        assertThat(statements.stream().filter(sql -> sql.contains("INTO vee_exceptions"))).hasSize(1);

        Instant end = start.plusSeconds(5 * HOUR);
        assertThat(rows("SELECT vee_status || ' ' || import_kwh FROM meter_readings", "recorded_at", meter, start, end))
                .containsExactly("VALID 1.5000", "VALID 1.5000", "FLAGGED 1.0000", "VALID 2.0000", "FLAGGED 1.0000");
        assertThat(rows("SELECT extract(epoch FROM recorded_at)::bigint || ' ' || reason_code FROM vee_exceptions",
                "recorded_at,reason_code", meter, start, end)).containsExactly(
                start.plusSeconds(2 * HOUR).getEpochSecond() + " LOW_POWER_FACTOR",
                start.plusSeconds(2 * HOUR).getEpochSecond() + " VOLTAGE_OUTSIDE_RANGE",
                start.plusSeconds(4 * HOUR).getEpochSecond() + " LOW_POWER_FACTOR");
        assertThat(anomalies(meter, start, end)).containsExactly("VOLTAGE_FAULT", "POWER_FACTOR_DROP");

        assertCounts(post(meter, batch), 0, 5, 0);
        assertThat(anomalies(meter, start, end)).hasSize(2);
    }

    @Test
    void keepsMissingFieldsAndTheStoredPrecision() throws Exception {
        String meter = meter();
        Instant start = midnight(2013, 1, 1);
        var full = reading(start, 0);
        full.putAll(Map.of("importKwh", new java.math.BigDecimal("1.2345"), "voltage",
                new java.math.BigDecimal("231.55"), "powerFactor", new java.math.BigDecimal("0.957")));
        var noVoltage = reading(start.plusSeconds(HOUR), 1);
        noVoltage.put("powerFactor", 0.9);
        var noPowerFactor = reading(start.plusSeconds(2 * HOUR), 1);
        noPowerFactor.put("voltage", 230);
        assertCounts(post(meter, List.of(full, noVoltage, noPowerFactor, reading(start.plusSeconds(3 * HOUR), 1))),
                4, 0, 0);

        assertThat(rows("""
                SELECT concat_ws(' ', import_kwh, export_kwh, coalesce(voltage::text,'-'),
                    coalesce(power_factor::text,'-'), reading_source) FROM meter_readings
                """, "recorded_at", meter, start, start.plusSeconds(4 * HOUR))).containsExactly(
                "1.2345 0.0000 231.55 0.957 AMI_STREAM", "1.0000 0.0000 - 0.900 AMI_STREAM",
                "1.0000 0.0000 230.00 - AMI_STREAM", "1.0000 0.0000 - - AMI_STREAM");
    }

    @Test
    void aRejectedRowRollsBackTheWholeImport() throws Exception {
        String meter = meter();
        Instant start = midnight(2014, 1, 1);
        Instant end = start.plusSeconds(3 * HOUR);
        var batch = List.of(reading(start, 1), faulty(start.plusSeconds(HOUR), 300, null),
                faulty(start.plusSeconds(2 * HOUR), 300, null));
        var invalid = new ArrayList<>(batch);
        invalid.set(2, reading(start.plusSeconds(2 * HOUR), -1));
        assertThat(post(meter, invalid).statusCode()).isEqualTo(400);
        assertThat(stored(meter, start, end)).isZero();

        // The database refuses the last row's exception, after the readings were inserted.
        db.sql("ALTER TABLE vee_exceptions ADD CONSTRAINT import_test_refusal CHECK (NOT (meter_id='" + meter
                + "' AND recorded_at='" + start.plusSeconds(2 * HOUR) + "')) NOT VALID").update();
        try {
            assertThat(post(meter, batch).statusCode()).isEqualTo(500);
        } finally {
            db.sql("ALTER TABLE vee_exceptions DROP CONSTRAINT import_test_refusal").update();
        }
        assertThat(stored(meter, start, end)).isZero();
        assertThat(anomalies(meter, start, end)).isEmpty();
        assertCounts(post(meter, batch), 3, 0, 2);
    }

    /** Both imports also create new chunks, whose table lock used to deadlock with the rows they both insert. */
    @Test
    void overlappingImportsAtTheSameTimeCountEachReadingOnce() throws Exception {
        String meter = meter();
        for (int year = 2001; year <= 2005; year++) {
            Instant start = midnight(year, 1, 1);
            Instant second = start.plusSeconds(20L * 24 * HOUR);
            // The second import's first chunk exists, so it holds rows before it needs a new chunk.
            assertCounts(post(meter, List.of(reading(second, 1))), 1, 0, 0);
            var requests = List.of(readings(start, 40 * 24), readings(second, 40 * 24)).stream().map(batch -> {
                try {
                    return client.sendAsync(request("POST", "/meters/" + meter + "/readings", batch,
                            demoToken("billing"), null, Map.of()), HttpResponse.BodyHandlers.ofString());
                } catch (Exception error) {
                    throw new IllegalStateException(error);
                }
            }).toList();

            int inserted = 0;
            int duplicates = 0;
            for (var pending : requests) {
                var response = pending.get();
                assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(200);
                inserted += json(response).path("inserted").asInt();
                duplicates += json(response).path("duplicates").asInt();
            }
            assertThat(inserted).isEqualTo(60 * 24 - 1);
            assertThat(duplicates).isEqualTo(20 * 24 + 1);
            assertThat(stored(meter, start, start.plusSeconds(60L * 24 * HOUR))).isEqualTo(60 * 24);
        }
    }

    /** One meter for the suite; each test uses its own years. */
    private String meter() throws Exception {
        if (registeredMeter == null) {
            String email = "import-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
            String customer = registerVerified(email, "9876501299");
            registeredMeter = json(call("GET", "/consumers/me", null, customer, null)).path("meters").get(0).path("id")
                    .asText();
        }
        return registeredMeter;
    }

    private HttpResponse<String> post(String meter, List<Map<String, Object>> batch) throws Exception {
        return post(meter, batch, "reading-import");
    }

    private HttpResponse<String> post(String meter, List<Map<String, Object>> batch, String requestId)
            throws Exception {
        return call("POST", "/meters/" + meter + "/readings", batch, demoToken("billing"), null,
                Map.of("X-Request-Id", requestId));
    }

    private void assertCounts(HttpResponse<String> response, int inserted, int duplicates, int flagged) {
        assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(200);
        var result = json(response);
        assertThat(List.of(result.path("inserted").asInt(), result.path("duplicates").asInt(),
                result.path("flagged").asInt())).containsExactly(inserted, duplicates, flagged);
    }

    private long stored(String meter, Instant from, Instant to) {
        return rows("SELECT vee_status FROM meter_readings", "recorded_at", meter, from, to).size();
    }

    private List<String> anomalies(String meter, Instant from, Instant to) {
        return db.sql("SELECT anomaly_type FROM meter_anomalies WHERE meter_id=CAST(? AS uuid) AND window_start>="
                + "CAST(? AS timestamptz) AND window_start<CAST(? AS timestamptz) ORDER BY window_start")
                .params(meter, from.toString(), to.toString()).query(String.class).list();
    }

    private List<String> rows(String select, String order, String meter, Instant from, Instant to) {
        return db.sql(select + " WHERE meter_id=CAST(? AS uuid) AND recorded_at>=CAST(? AS timestamptz)"
                + " AND recorded_at<CAST(? AS timestamptz) ORDER BY " + order)
                .params(meter, from.toString(), to.toString()).query(String.class).list();
    }

    private static List<Map<String, Object>> readings(Instant start, int count) {
        var batch = new ArrayList<Map<String, Object>>();
        for (int hour = 0; hour < count; hour++) {
            batch.add(reading(start.plusSeconds((long) hour * HOUR), 1.25));
        }
        return batch;
    }

    private static Map<String, Object> reading(Instant start, Number importKwh) {
        return new HashMap<>(Map.of("start", start.toString(), "importKwh", importKwh, "exportKwh", 0));
    }

    private static Map<String, Object> faulty(Instant start, Integer voltage, Double powerFactor) {
        var reading = reading(start, 1);
        reading.put("voltage", voltage);
        reading.put("powerFactor", powerFactor);
        return reading;
    }

    private static Instant midnight(int year, int month, int day) {
        return LocalDate.of(year, month, day).atStartOfDay(INDIA).toInstant();
    }
}
