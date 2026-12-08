package com.powerbill;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.Test;

/**
 * Pins the inbox endpoints' JSON byte for byte, so a change in how the notification module stores or reads its rows
 * cannot change what the frontend receives.
 */
class NotificationInboxFlowTests extends IntegrationTestSupport {

    private static final String NEWER = """
            {"id":"%s","category":"OUTAGE","title":"Transformer fire","message":"Status: investigating.",\
            "link":null,"isRead":%s,"createdAt":"2026-01-03T03:04:05Z"}""";
    private static final String OLDER = """
            {"id":"%s","category":"BILLING","title":"Your bill is ready","message":"₹1,200.00 is due by 5 Jan 2026.",\
            "link":"/app/bills?bill=1","isRead":%s,"createdAt":"2026-01-02T03:04:05.123456Z"}""";

    @Test
    void listsAndMarksInAppNotificationsWithUnchangedJson() throws Exception {
        String email = "inbox-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
        String phone = "7" + ThreadLocalRandom.current().nextInt(100_000_000, 1_000_000_000);
        String token = registerVerified(email, phone);
        UUID user = UUID.fromString(json(call("GET", "/auth/me", null, token, null)).path("id").asText());

        UUID older = UUID.randomUUID();
        UUID newer = UUID.randomUUID();
        UUID mailed = UUID.randomUUID();
        insert(older, user, "IN_APP", "BILLING", "Your bill is ready", "₹1,200.00 is due by 5 Jan 2026.",
                "/app/bills?bill=1", "2026-01-02 03:04:05.123456+00");
        insert(newer, user, "IN_APP", "OUTAGE", "Transformer fire", "Status: investigating.", null,
                "2026-01-03 03:04:05+00");
        insert(mailed, user, "EMAIL", "PAYMENT", "Payment received", "Not part of the in-app inbox.", null,
                "2026-01-04 03:04:05+00");

        var inbox = call("GET", "/notifications", null, token, null);
        assertThat(inbox.statusCode()).isEqualTo(200);
        assertThat(inbox.body()).isEqualTo("{\"items\":[" + NEWER.formatted(newer, false) + ","
                + OLDER.formatted(older, false) + "],\"unread\":2}");
        assertThat(call("GET", "/notifications?limit=1", null, token, null).body())
                .isEqualTo("{\"items\":[" + NEWER.formatted(newer, false) + "],\"unread\":2}");

        var read = call("PATCH", "/notifications/" + older + "/read", null, token, null);
        assertThat(read.statusCode()).isEqualTo(200);
        assertThat(read.body()).isEqualTo("{\"unread\":1}");
        assertThat(call("PATCH", "/notifications/" + UUID.randomUUID() + "/read", null, token, null).statusCode())
                .isEqualTo(404);
        assertThat(call("GET", "/notifications?unreadOnly=true", null, token, null).body())
                .isEqualTo("{\"items\":[" + NEWER.formatted(newer, false) + "],\"unread\":1}");

        // Another user's notification is not found, and stays unread.
        UUID stranger = UUID.randomUUID();
        db.sql("""
                INSERT INTO users(id,email,password_hash,full_name,mobile_number,role)
                VALUES (?,?,'not-a-hash','Another Customer','9000000099','CUSTOMER')
                """).params(stranger, "stranger-" + stranger + "@example.test").update();
        UUID foreign = UUID.randomUUID();
        insert(foreign, stranger, "IN_APP", "BILLING", "Not yours", "Belongs to another user.", null,
                "2026-01-05 03:04:05+00");
        assertThat(call("PATCH", "/notifications/" + foreign + "/read", null, token, null).statusCode()).isEqualTo(404);
        assertThat(db.sql("SELECT is_read FROM notifications WHERE id=?").param(foreign).query(Boolean.class).single())
                .isFalse();

        var all = call("PATCH", "/notifications/read-all", null, token, null);
        assertThat(all.statusCode()).isEqualTo(200);
        assertThat(all.body()).isEqualTo("{\"unread\":0}");
        assertThat(call("GET", "/notifications", null, token, null).body()).isEqualTo("{\"items\":["
                + NEWER.formatted(newer, true) + "," + OLDER.formatted(older, true) + "],\"unread\":0}");
        // Read-all covers every channel, as it always has.
        assertThat(db.sql("SELECT is_read FROM notifications WHERE id=?").param(mailed).query(Boolean.class).single())
                .isTrue();
    }

    private void insert(UUID id, UUID user, String channel, String category, String title, String message, String link,
            String createdAt) {
        db.sql("""
                INSERT INTO notifications(id,user_id,channel,category,title,message,link,created_at)
                VALUES (?,?,?,?,?,?,?,CAST(? AS timestamptz))
                """).params(id, user, channel, category, title, message, link, createdAt).update();
    }
}
