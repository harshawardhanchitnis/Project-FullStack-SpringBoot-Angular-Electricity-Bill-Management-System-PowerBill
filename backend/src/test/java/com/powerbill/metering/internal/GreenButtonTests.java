package com.powerbill.metering.internal;

import static java.math.BigDecimal.ZERO;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import com.powerbill.metering.MeterUsage.Reading;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Green Button (ESPI Atom) export and the parser's checks on uploaded feeds. */
class GreenButtonTests {
    /** Midnight on 1 January 2026 in Asia/Kolkata. */
    private static final Instant HOUR = Instant.parse("2025-12-31T18:30:00Z");
    private static final long START = HOUR.getEpochSecond();

    private final GreenButton greenButton = new GreenButton();

    // ----- Export -----

    @Test
    void exportSkipsFlaggedReadingsAndMarksEstimatedOnesAndParsesBack() {
        var readings = List.of(
                new Reading(HOUR, new BigDecimal("1.2345"), new BigDecimal("0.5"), null, null, "AMI_STREAM", "VALID"),
                new Reading(HOUR.plusSeconds(3600), new BigDecimal("9"), ZERO, null, null, "AMI_STREAM", "FLAGGED"),
                new Reading(HOUR.plusSeconds(7200), new BigDecimal("0.75"), ZERO, null, null, "MANUAL", "ESTIMATED"));

        String xml = greenButton.export(readings);

        assertThat(xml).contains("<espi:quality>8</espi:quality>").doesNotContain("<espi:value>90000</espi:value>");
        var parsed = greenButton.parse(xml);
        assertThat(parsed).hasSize(2);
        assertThat(parsed.get(0).start()).isEqualTo(HOUR);
        assertThat(parsed.get(0).importKwh()).isEqualByComparingTo("1.2345");
        assertThat(parsed.get(0).exportKwh()).isEqualByComparingTo("0.5");
        assertThat(parsed.get(0).estimated()).isFalse();
        assertThat(parsed.get(1).start()).isEqualTo(HOUR.plusSeconds(7200));
        assertThat(parsed.get(1).importKwh()).isEqualByComparingTo("0.75");
        assertThat(parsed.get(1).estimated()).isTrue();
    }

    @Test
    void exportOfNoReadingsHasEmptyIntervalBlocks() {
        String xml = greenButton.export(List.of());

        assertThat(xml).contains("<espi:IntervalBlock></espi:IntervalBlock>").doesNotContain("<espi:interval>");
        // Such a feed has nothing to import.
        rejects(xml);
    }

    // ----- Parse -----

    @Test
    void parsesAnImportOnlyFeedWithExportAsZero() {
        var parsed = greenButton.parse(feed(usagePoint(), meterReading("/mr/1", "/rt/1"), readingType("/rt/1", 72, 1, 0),
                block("/mr/1", reading(START, 3600, "1500", null) + reading(START + 3600, 3600, "250", "0"))));

        assertThat(parsed).hasSize(2);
        assertThat(parsed.get(0).importKwh()).isEqualByComparingTo("1.5");
        assertThat(parsed.get(0).exportKwh()).isEqualByComparingTo("0");
        assertThat(parsed.get(1).importKwh()).isEqualByComparingTo("0.25");
        assertThat(parsed.get(1).estimated()).isFalse();
    }

    @Test
    void parsesAnExportOnlyFeedWithImportAsZeroAndAppliesTheMultiplier() {
        var parsed = greenButton.parse(feed(usagePoint(), meterReading("/mr/19", "/rt/19"),
                readingType("/rt/19", 72, 19, 3), block("/mr/19", reading(START, 3600, "2", null))));

        assertThat(parsed).singleElement().satisfies(input -> {
            assertThat(input.importKwh()).isEqualByComparingTo("0");
            assertThat(input.exportKwh()).isEqualByComparingTo("2");
        });
    }

    @Test
    void treatsQualityNineAsEstimatedAndIgnoresElementsOutsideTheirParents() {
        // The uom, start and quality elements outside a ReadingType or IntervalReading do not change anything.
        String stray = "<espi:uom>38</espi:uom><espi:flowDirection>5</espi:flowDirection>"
                + "<espi:powerOfTenMultiplier>9</espi:powerOfTenMultiplier><espi:start>-5</espi:start>"
                + "<espi:duration>60</espi:duration><espi:value>7</espi:value><espi:quality>10</espi:quality>";
        var parsed = greenButton.parse(feed(entry("/up", null, null, "<espi:UsagePoint>" + stray + "</espi:UsagePoint>"),
                meterReading("/mr/1", "/rt/1"), readingType("/rt/1", 72, 1, 0),
                block("/mr/1", reading(START, 3600, "1000", "9"))));

        assertThat(parsed).singleElement().satisfies(input -> {
            assertThat(input.estimated()).isTrue();
            assertThat(input.importKwh()).isEqualByComparingTo("1");
        });
    }

    @Test
    void usesTheFirstRelatedReadingTypeThatIsSupported() {
        var parsed = greenButton.parse(feed(usagePoint(),
                entry("/mr/1", "/up", null, "<link rel=\"related\"/><espi:MeterReading/>"),
                meterReadingWith("/mr/2", "/rt/bad", "/rt/good"), readingType("/rt/bad", 38, 1, 0),
                readingType("/rt/good", 72, 1, -3), block("/mr/2", reading(START, 3600, "500", null))));

        assertThat(parsed).singleElement().satisfies(input -> assertThat(input.importKwh())
                .isEqualByComparingTo("0.0005"));
    }

    @Test
    void rejectsAFeedOverTheSizeLimit() {
        rejects(" ".repeat(2_000_001));
    }

    @Test
    void rejectsADocumentTypeDeclaration() {
        rejects("<?xml version=\"1.0\"?><!DOCTYPE feed [<!ENTITY x \"y\">]>"
                + feed(usagePoint(), meterReading("/mr/1", "/rt/1"), readingType("/rt/1", 72, 1, 0),
                        block("/mr/1", reading(START, 3600, "1000", null))));
    }

    @Test
    void rejectsADocumentWhoseRootIsNotAnAtomFeed() {
        rejects("<entry xmlns=\"http://www.w3.org/2005/Atom\"/>");
        rejects("<feed xmlns=\"urn:other\"/>");
        rejects("<feed");
    }

    @Test
    void rejectsAFeedWithoutExactlyOneUsagePoint() {
        String channel = meterReading("/mr/1", "/rt/1") + readingType("/rt/1", 72, 1, 0)
                + block("/mr/1", reading(START, 3600, "1000", null));

        rejects(feed(channel));
        rejects(feed(usagePoint(), usagePoint(), channel));
    }

    @Test
    void rejectsAFeedWithoutReadings() {
        rejects(feed(usagePoint(), meterReading("/mr/1", "/rt/1"), readingType("/rt/1", 72, 1, 0)));
    }

    @Test
    void rejectsAReadingMarkedInvalid() {
        rejects(feed(usagePoint(), meterReading("/mr/1", "/rt/1"), readingType("/rt/1", 72, 1, 0),
                block("/mr/1", reading(START, 3600, "1000", "10"))));
    }

    @ParameterizedTest(name = "uom {0}, direction {1}, multiplier {2}")
    @CsvSource({"38,1,0", "72,5,0", "72,1,-4", "72,1,7"})
    void rejectsReadingsWhoseTypeIsNotHourlyWattHoursInOneDirection(int uom, int direction, int multiplier) {
        rejects(feed(usagePoint(), meterReading("/mr/1", "/rt/1"), readingType("/rt/1", uom, direction, multiplier),
                block("/mr/1", reading(START, 3600, "1000", null))));
    }

    @Test
    void rejectsReadingsWithoutAnUpLinkStartDurationOrValue() {
        String head = usagePoint() + meterReading("/mr/1", "/rt/1") + readingType("/rt/1", 72, 1, 0);

        rejects(feed(head, entry("/mr/1/IntervalBlock/1", null, null,
                "<espi:IntervalBlock>" + reading(START, 3600, "1000", null) + "</espi:IntervalBlock>")));
        rejects(feed(head, block("/mr/1", "<espi:IntervalReading><espi:timePeriod><espi:duration>3600</espi:duration>"
                + "</espi:timePeriod><espi:value>1000</espi:value></espi:IntervalReading>")));
        rejects(feed(head, block("/mr/1", reading(START, 900, "1000", null))));
        rejects(feed(head, block("/mr/1", "<espi:IntervalReading><espi:timePeriod><espi:duration>3600</espi:duration>"
                + "<espi:start>" + START + "</espi:start></espi:timePeriod></espi:IntervalReading>")));
    }

    @Test
    void rejectsMoreThanFourThousandReadings() {
        var readings = new StringBuilder();
        for (int i = 0; i <= 4000; i++) {
            readings.append(reading(START + i * 3600L, 3600, "1", null));
        }

        rejects(feed(usagePoint(), meterReading("/mr/1", "/rt/1"), readingType("/rt/1", 72, 1, 0),
                block("/mr/1", readings.toString())));
    }

    @Test
    void rejectsTheSameHourTwiceInOneChannel() {
        rejects(feed(usagePoint(), meterReading("/mr/1", "/rt/1"), readingType("/rt/1", 72, 1, 0),
                block("/mr/1", reading(START, 3600, "1000", null) + reading(START, 3600, "2000", null))));
    }

    @Test
    void rejectsReadingsForAMeterReadingWithoutAKnownType() {
        rejects(feed(usagePoint(), meterReading("/mr/1", "/rt/missing"), readingType("/rt/1", 72, 1, 0),
                block("/mr/1", reading(START, 3600, "1000", null))));
        rejects(feed(usagePoint(), readingType("/rt/1", 72, 1, 0), block("/mr/unknown",
                reading(START, 3600, "1000", null))));
    }

    @Test
    void rejectsNumbersThatDoNotParse() {
        rejects(feed(usagePoint(), meterReading("/mr/1", "/rt/1"), readingType("/rt/1", 72, 1, 0),
                block("/mr/1", reading(START, 3600, "lots", null))));
        rejects(feed(usagePoint(), meterReading("/mr/1", "/rt/1"),
                entry("/rt/1", null, null, "<espi:ReadingType><espi:uom>Wh</espi:uom></espi:ReadingType>"),
                block("/mr/1", reading(START, 3600, "1000", null))));
    }

    // ----- Helpers -----

    private void rejects(String xml) {
        assertThatThrownBy(() -> greenButton.parse(xml)).isInstanceOfSatisfying(ResponseStatusException.class, error -> {
            assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(error.getReason()).isEqualTo(
                    "Supply an ESPI Atom feed for one meter using hourly imported or exported watt-hour readings.");
        });
    }

    private static String feed(String... entries) {
        return "<feed xmlns=\"http://www.w3.org/2005/Atom\" xmlns:espi=\"http://naesb.org/espi\"><title>Usage</title>"
                + String.join("", entries) + "</feed>";
    }

    private static String usagePoint() {
        return entry("/up", null, null, "<espi:UsagePoint><espi:ServiceCategory><espi:kind>0</espi:kind>"
                + "</espi:ServiceCategory></espi:UsagePoint>");
    }

    private static String meterReading(String self, String type) {
        return entry(self, "/up", type, "<espi:MeterReading/>");
    }

    private static String meterReadingWith(String self, String firstType, String secondType) {
        return "<entry><link rel=\"self\" href=\"" + self + "\"/><link rel=\"related\" href=\"" + firstType + "\"/>"
                + "<link rel=\"related\" href=\"" + secondType + "\"/><content><espi:MeterReading/></content></entry>";
    }

    private static String readingType(String self, int uom, int direction, int multiplier) {
        return entry(self, null, null, "<espi:ReadingType><espi:accumulationBehaviour>4</espi:accumulationBehaviour>"
                + "<espi:flowDirection>" + direction + "</espi:flowDirection>"
                + "<espi:intervalLength>3600</espi:intervalLength>"
                + "<espi:powerOfTenMultiplier>" + multiplier + "</espi:powerOfTenMultiplier>"
                + "<espi:uom>" + uom + "</espi:uom></espi:ReadingType>");
    }

    private static String block(String meterReading, String readings) {
        return entry(meterReading + "/IntervalBlock/1", meterReading, null,
                "<espi:IntervalBlock>" + readings + "</espi:IntervalBlock>");
    }

    private static String reading(long start, long duration, String value, String quality) {
        String marker = quality == null ? ""
                : "<espi:ReadingQuality><espi:quality>" + quality + "</espi:quality></espi:ReadingQuality>";
        return "<espi:IntervalReading>" + marker + "<espi:timePeriod><espi:duration>" + duration
                + "</espi:duration><espi:start>" + start + "</espi:start></espi:timePeriod><espi:value>" + value
                + "</espi:value></espi:IntervalReading>";
    }

    private static String entry(String self, String up, String related, String content) {
        var out = new StringBuilder("<entry>");
        if (self != null) {
            out.append("<link rel=\"self\" href=\"").append(self).append("\"/>");
        }
        if (up != null) {
            out.append("<link rel=\"up\" href=\"").append(up).append("\"/>");
        }
        if (related != null) {
            out.append("<link rel=\"related\" href=\"").append(related).append("\"/>");
        }
        return out.append("<content type=\"application/xml\">").append(content).append("</content></entry>").toString();
    }
}
