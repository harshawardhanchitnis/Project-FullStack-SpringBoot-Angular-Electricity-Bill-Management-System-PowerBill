package com.powerbill.metering.internal;

import static java.math.BigDecimal.ZERO;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import com.powerbill.audit.AuditAction;
import com.powerbill.common.RequestContext;
import com.powerbill.consumer.MeterDirectory;
import com.powerbill.consumer.MeterDirectory.Meter;
import com.powerbill.metering.MeterUsage;
import jakarta.validation.constraints.NotNull;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

@Service
class MeteringService implements MeterUsage, com.powerbill.metering.AnomalyRegistry {

    private final ReadingStore store;
    private final MeterDirectory directory;
    private final ApplicationEventPublisher events;
    private final ObjectMapper json;

    MeteringService(ReadingStore store, MeterDirectory directory, ApplicationEventPublisher events, ObjectMapper json) {
        this.store = store;
        this.directory = directory;
        this.events = events;
        this.json = json;
    }

    @Transactional
    Ingestion ingest(UUID id, List<Input> batch, String source, Jwt actor, RequestContext request) {
        Meter meter = directory.meter(id);
        if (!meter.status().equals("ACTIVE")) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The meter is not active.");
        }
        if (batch.isEmpty() || batch.size() > 2000) {
            throw invalid("Supply between 1 and 2000 hourly readings.");
        }
        batch.forEach(MeteringService::checkInput);
        List<Input> readings = batch.stream().sorted(Comparator.comparing(Input::start)).toList();
        if (readings.stream().map(Input::start).distinct().count() != readings.size()) {
            throw invalid("Each interval can appear only once in a batch.");
        }
        var failures = new LinkedHashMap<Instant, List<String>>();
        var rows = new ArrayList<Reading>();
        for (Input input : readings) {
            var reasons = vee(meter, input);
            if (!reasons.isEmpty()) {
                failures.put(input.start(), reasons);
            }
            String quality = !reasons.isEmpty() ? "FLAGGED"
                    : source.equals("GREEN_BUTTON") && input.estimated() ? "ESTIMATED" : "VALID";
            rows.add(new Reading(input.start(), input.importKwh(), input.exportKwh(), input.voltage(),
                    input.powerFactor(), source, quality));
        }
        var inserted = store.writeAll(id, rows);
        // An hour that already had a reading keeps it, so only new readings are flagged.
        failures.keySet().retainAll(inserted);
        if (!failures.isEmpty()) {
            store.exceptions(id, failures.entrySet().stream().flatMap(failure -> failure.getValue().stream()
                    .map(reason -> new ReadingStore.VeeException(failure.getKey(), reason))).toList());
        }
        failures.forEach((start, reasons) -> record(id, start, start.plusSeconds(3600),
                anomalyType(reasons.getFirst()), "HIGH", BigDecimal.valueOf(75),
                reasons.stream().map(reason -> new Reason(reason, veeDetail(reason))).toList(), "VEE"));
        int written = inserted.size();
        int flagged = failures.size();
        audit("METER_READINGS_INGESTED", "METER", id, actor, request,
                Map.of("inserted", written, "flagged", flagged, "source", source));
        return new Ingestion(written, readings.size() - written, flagged);
    }

    @Override
    public List<Reading> intervalReadings(UUID meterId, Instant from, Instant to) {
        validateRange(from, to);
        return store.readings(meterId, from, to);
    }

    /** Hourly readings for staff with the hours that have no reading, over at most seven days. */
    List<com.powerbill.consumer.MeterDirectory.Meter> searchMeters(String text, int limit) {
        return directory.searchMeters(text, limit);
    }

    Intervals staffIntervals(UUID meterId, Instant from, Instant to) {
        if (!from.isBefore(to) || java.time.Duration.between(from, to).compareTo(java.time.Duration.ofDays(7)) > 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a window of up to seven days.");
        }
        var meter = directory.meter(meterId);
        var readings = store.readings(meterId, from, to);
        var present = new java.util.HashSet<Instant>();
        readings.forEach(reading -> present.add(reading.start()));
        var missing = new ArrayList<Instant>();
        // Intervals start on IST hours, which fall on half past the hour in UTC.
        Instant first = from.atZone(BILLING_ZONE).truncatedTo(java.time.temporal.ChronoUnit.HOURS).toInstant();
        for (Instant hour = first; hour.isBefore(to);
                hour = hour.plus(java.time.Duration.ofHours(1))) {
            if (!present.contains(hour) && hour.isBefore(Instant.now())) {
                missing.add(hour);
            }
        }
        long flagged = readings.stream().filter(reading -> reading.quality().equals("FLAGGED")).count();
        return new Intervals(meter.id(), meter.meterSerial(), readings, missing, flagged);
    }

    record Intervals(UUID meterId, String meterSerial, List<Reading> readings, List<Instant> missing,
            long flaggedCount) {}

    @Override
    @Transactional
    public java.util.Optional<UUID> record(UUID meterId, Instant windowStart, Instant windowEnd, String type,
            String severity, BigDecimal score, List<Reason> reasons, String source) {
        var created = store.anomaly(meterId, windowStart, windowEnd, type, severity, score,
                json.writeValueAsString(reasons));
        created.ifPresent(anomaly -> events.publishEvent(new com.powerbill.metering.MeteringEvents.AnomalyFlagged(
                anomaly, meterId, type, severity, score, reasons.isEmpty() ? type : reasons.getFirst().detail(),
                windowStart, source)));
        return created;
    }

    @Override
    public List<Summary> forMeter(UUID meterId, int limit) {
        return store.forMeter(meterId, Math.min(Math.max(limit, 1), 50));
    }

    @Override
    public Statistics statistics() {
        return store.statistics();
    }

    @Override
    public List<DailyUsage> dailyUsage(UUID meterId, LocalDate from, LocalDate to) {
        return store.daily(meterId, from.atStartOfDay(BILLING_ZONE).toInstant(), to.atStartOfDay(BILLING_ZONE).toInstant());
    }

    @Override
    public List<HourlyUsage> hourlyProfile(UUID meterId, LocalDate from, LocalDate to) {
        return store.hourly(meterId, from.atStartOfDay(BILLING_ZONE).toInstant(), to.atStartOfDay(BILLING_ZONE).toInstant());
    }

    @Override
    public java.util.Map<UUID, Totals> totalsByMeter(LocalDate from, LocalDate to) {
        return store.totals(from.atStartOfDay(BILLING_ZONE).toInstant(), to.atStartOfDay(BILLING_ZONE).toInstant());
    }

    @Override
    public java.util.Map<UUID, Integer> openByMeter() {
        return store.openAnomaliesByMeter();
    }

    private static String veeDetail(String reason) {
        return switch (reason) {
            case "ABOVE_SANCTIONED_LOAD" -> "Hourly import exceeded 1.5x the sanctioned load";
            case "UNEXPECTED_EXPORT" -> "Energy export recorded on a meter without net metering";
            case "VOLTAGE_OUTSIDE_RANGE" -> "Voltage outside the 180 V to 270 V band";
            default -> "Power factor fell below 0.70";
        };
    }

    @Transactional
    Reading estimate(UUID id, Instant start, Jwt actor, RequestContext request) {
        if (start == null) {
            throw invalid("Specify the start of the missing hour.");
        }
        Meter meter = directory.meter(id);
        checkInput(new Input(start, ZERO, ZERO, null, null));
        BigDecimal imported = store.historicalMean(id, start, false);
        BigDecimal exported = meter.solarNetMetering() ? store.historicalMean(id, start, true) : ZERO;
        if (imported == null || exported == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "At least three valid readings from the same hour in the past seven days are required.");
        }
        var result = new Reading(start, imported, exported, null, null, "MANUAL", "ESTIMATED");
        if (store.write(id, result) != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A reading already exists for this hour.");
        }
        audit("METER_READING_ESTIMATED", "METER", id, actor, request, Map.of("start", start.toString()));
        return result;
    }

    @Transactional
    Reading correct(UUID id, Input input, String note, Jwt actor, RequestContext request) {
        if (input == null || note == null || note.isBlank() || note.length() > 500) {
            throw invalid("Supply the revised reading and a short reason.");
        }
        Meter meter = directory.meter(id);
        checkInput(input);
        if (!vee(meter, input).isEmpty()) {
            throw invalid("The revised reading still fails data quality checks.");
        }
        Reading old = store.readings(id, input.start(), input.start().plusSeconds(3600)).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Reading was not found."));
        var result = new Reading(input.start(), input.importKwh(), input.exportKwh(), input.voltage(),
                input.powerFactor(), "MANUAL", "VALID");
        store.correct(id, old, result, UUID.fromString(actor.getSubject()), note.strip(),
                json.writeValueAsString(old), json.writeValueAsString(result));
        audit("METER_READING_CORRECTED", "METER", id, actor, request, Map.of("start", input.start().toString()));
        return result;
    }

    Object customerReadings(UUID customer, UUID meter, Instant from, Instant to, String mode) {
        directory.customerMeter(customer, meter);
        validateRange(from, to);
        return switch (mode) {
            case "hourly" -> intervalReadings(meter, from, to);
            case "daily", "monthly" -> {
                if (!from.atZone(BILLING_ZONE).toLocalTime().equals(java.time.LocalTime.MIDNIGHT)
                        || !to.atZone(BILLING_ZONE).toLocalTime().equals(java.time.LocalTime.MIDNIGHT)) {
                    throw invalid("Daily and monthly ranges must begin and end at midnight in Asia/Kolkata.");
                }
                yield store.totals(meter, from, to, mode);
            }
            default -> throw invalid("Select hourly, daily, or monthly granularity.");
        };
    }

    List<Reading> export(UUID customer, UUID meter, Instant from, Instant to) {
        directory.customerMeter(customer, meter);
        return intervalReadings(meter, from, to);
    }

    List<ReadingStore.Anomaly> anomalies(String status, int page, int size) {
        if (page < 0 || size < 1 || size > 100 || page > Integer.MAX_VALUE / size
                || (status != null && !status.matches(ANOMALY_STATUS))) {
            throw invalid("The status, page, or size is invalid.");
        }
        return store.anomalies(status, size, page * size);
    }

    @Transactional
    ReadingStore.Anomaly resolve(UUID id, String status, String notes, Jwt actor, RequestContext request) {
        if (!status.matches(ANOMALY_STATUS) || status.equals("OPEN") || (notes != null && notes.length() > 1000)) {
            throw invalid("Select an investigation outcome and use at most 1000 characters in the notes.");
        }
        var anomaly = store.resolve(id, UUID.fromString(actor.getSubject()), status, notes);
        audit("METER_ANOMALY_UPDATED", "METER_ANOMALY", id, actor, request, Map.of("status", status));
        return anomaly;
    }

    private void audit(String action, String type, UUID id, Jwt actor, RequestContext request,
            Map<String, Object> changes) {
        events.publishEvent(AuditAction.record(action, type, id, UUID.fromString(actor.getSubject()),
                actor.getClaimAsString("role"), request, changes));
    }

    private static void validateRange(Instant from, Instant to) {
        if (!from.isBefore(to) || Duration.between(from, to).compareTo(Duration.ofDays(370)) > 0) {
            throw invalid("Use an increasing range of at most 370 days.");
        }
    }

    private static void checkInput(Input value) {
        if (value.start() == null || value.importKwh() == null || value.exportKwh() == null) {
            throw invalid("Supply a timestamp and import and export energy for each reading.");
        }
        var local = value.start().atZone(BILLING_ZONE);
        if (local.getMinute() != 0 || local.getSecond() != 0 || local.getNano() != 0
                || value.start().isAfter(Instant.now())
                || local.toLocalDate().isBefore(LocalDate.of(2000, 1, 1))) {
            throw invalid("Reading timestamps must begin at a past Asia/Kolkata hour.");
        }
        checkDecimal(value.importKwh(), ZERO, new BigDecimal("99999999.9999"), 4);
        checkDecimal(value.exportKwh(), ZERO, new BigDecimal("99999999.9999"), 4);
        if (value.voltage() != null) {
            checkDecimal(value.voltage(), ZERO, new BigDecimal("9999.99"), 2);
        }
        if (value.powerFactor() != null) {
            checkDecimal(value.powerFactor(), ZERO, BigDecimal.ONE, 3);
        }
    }

    private static void checkDecimal(BigDecimal value, BigDecimal min, BigDecimal max, int places) {
        if (value.compareTo(min) < 0 || value.compareTo(max) > 0 || value.stripTrailingZeros().scale() > places) {
            throw invalid("A reading value is outside its supported range or precision.");
        }
    }

    private static List<String> vee(Meter meter, Input input) {
        List<String> reasons = new ArrayList<>();
        if (input.importKwh().compareTo(meter.sanctionedLoadKw().multiply(new BigDecimal("1.5"))) > 0) {
            reasons.add("ABOVE_SANCTIONED_LOAD");
        }
        if (!meter.solarNetMetering() && input.exportKwh().signum() > 0) {
            reasons.add("UNEXPECTED_EXPORT");
        }
        if (input.voltage() != null && (input.voltage().compareTo(BigDecimal.valueOf(180)) < 0
                || input.voltage().compareTo(BigDecimal.valueOf(270)) > 0)) {
            reasons.add("VOLTAGE_OUTSIDE_RANGE");
        }
        if (input.powerFactor() != null && input.powerFactor().compareTo(new BigDecimal("0.70")) < 0) {
            reasons.add("LOW_POWER_FACTOR");
        }
        return reasons;
    }

    private static String anomalyType(String reason) {
        return switch (reason) {
            case "ABOVE_SANCTIONED_LOAD" -> "SPIKE";
            case "UNEXPECTED_EXPORT" -> "TAMPER_SUSPECTED";
            case "VOLTAGE_OUTSIDE_RANGE" -> "VOLTAGE_FAULT";
            default -> "POWER_FACTOR_DROP";
        };
    }

    private static ResponseStatusException invalid(String detail) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, detail);
    }

    static final String ANOMALY_STATUS = "OPEN|INVESTIGATING|CONFIRMED_FAULT|CONFIRMED_TAMPER|FALSE_POSITIVE";
    record Input(@NotNull Instant start, @NotNull BigDecimal importKwh, @NotNull BigDecimal exportKwh,
            BigDecimal voltage, BigDecimal powerFactor, Boolean estimated) {
        Input {
            estimated = Boolean.TRUE.equals(estimated);
        }

        Input(Instant start, BigDecimal importKwh, BigDecimal exportKwh, BigDecimal voltage, BigDecimal powerFactor) {
            this(start, importKwh, exportKwh, voltage, powerFactor, false);
        }
    }
    record Ingestion(int inserted, int duplicates, int flagged) {}
}
