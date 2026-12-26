package com.powerbill;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Keyset paging of the operations bill list. */
class BillListPagingTests extends IntegrationTestSupport {

    @Test
    void cursorPagingReturnsEveryBillOnceWhileBillsAreAddedBetweenPages() throws Exception {
        String billing = demoToken("billing");
        // New bills go on an account made for this test, so no other test sees them.
        String customer = registerVerified("paging@example.test", "9876500002");
        UUID account = UUID.fromString(json(call("GET", "/consumers/me", null, customer, null)).path("account")
                .path("id").asText());
        UUID meter = UUID.fromString(json(call("GET", "/consumers/me/meters", null, customer, null)).get(0)
                .path("id").asText());
        UUID template = db.sql("SELECT id FROM bills WHERE status='PAID' ORDER BY issued_at,id LIMIT 1")
                .query(UUID.class).single();
        Set<UUID> existing = new HashSet<>(db.sql("SELECT id FROM bills").query(UUID.class).list());
        assertThat(existing).hasSizeGreaterThan(60);

        List<UUID> seen = new ArrayList<>();
        Set<UUID> stillAhead = new HashSet<>();
        String cursor = null;
        int pages = 0;
        do {
            var response = call("GET", "/ops/bills?size=25" + (cursor == null ? "" : "&cursor=" + cursor), null,
                    billing, null);
            assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(200);
            JsonNode page = json(response);
            assertThat(page.has("totalElements")).isFalse();
            assertThat(page.path("content").size()).isLessThanOrEqualTo(25);
            page.path("content").forEach(bill -> seen.add(UUID.fromString(bill.path("id").asText())));
            cursor = page.path("next").isNull() ? null : page.path("next").asText();
            if (cursor != null) {
                // One bill sorts before the pages already read (newest period), the other after every bill so far, each
                // older than the last, so it is still ahead even when the next page starts among the added ones.
                // With offset paging the first would push a row already shown onto the next page.
                copyBill(template, account, meter, 2099 - pages / 12, pages % 12 + 1);
                stillAhead.add(copyBill(template, account, meter, 2019 - pages / 12, 12 - pages % 12));
            }
            pages++;
        } while (cursor != null && pages < 100);

        assertThat(pages).isGreaterThan(2).isLessThan(100);
        assertThat(seen).doesNotHaveDuplicates().containsAll(existing).containsAll(stillAhead);
    }

    @Test
    void rejectsAnEditedCursorOrOneMadeForOtherFiltersAndStillServesOffsetPages() throws Exception {
        String billing = demoToken("billing");
        var first = json(call("GET", "/ops/bills?size=2", null, billing, null));
        String next = first.path("next").asText();
        assertThat(first.path("content").size()).isEqualTo(2);
        assertThat(next).isNotBlank();
        var second = call("GET", "/ops/bills?size=2&cursor=" + next, null, billing, null);
        assertThat(second.statusCode()).withFailMessage(second.body()).isEqualTo(200);

        String edited = (next.charAt(0) == 'A' ? "B" : "A") + next.substring(1);
        for (String query : List.of("size=2&cursor=" + edited, "size=2&status=PAID&cursor=" + next,
                "size=2&cursor=not-a-cursor", "size=2&page=1&cursor=" + next)) {
            var rejected = call("GET", "/ops/bills?" + query, null, billing, null);
            assertThat(rejected.statusCode()).withFailMessage(query + " -> " + rejected.body()).isEqualTo(400);
        }

        // The deprecated page parameter still returns offset pages with a total, in the same order.
        var legacy = json(call("GET", "/ops/bills?size=2&page=1", null, billing, null));
        assertThat(legacy.path("page").asInt()).isEqualTo(1);
        assertThat(legacy.path("totalElements").asLong()).isGreaterThan(4);
        assertThat(legacy.path("content")).isEqualTo(json(second).path("content"));
    }

    private UUID copyBill(UUID template, UUID account, UUID meter, int year, int month) {
        UUID id = UUID.randomUUID();
        db.sql("""
                INSERT INTO bills
                SELECT (jsonb_populate_record(NULL::bills, to_jsonb(b) || jsonb_build_object(
                    'id', CAST(:id AS uuid), 'bill_number', CAST(:number AS text),
                    'consumer_account_id', CAST(:account AS uuid), 'meter_id', CAST(:meter AS uuid),
                    'billing_year', CAST(:year AS integer), 'billing_month', CAST(:month AS integer),
                    'billing_run_id', NULL, 'issued_at', now(), 'created_at', now(), 'updated_at', now(),
                    'version', 0))).*
                FROM bills b WHERE b.id=:template
                """).param("id", id).param("number", "TEST-PAGE-" + year + "-" + month).param("account", account)
                .param("meter", meter).param("year", year).param("month", month).param("template", template)
                .update();
        return id;
    }
}
