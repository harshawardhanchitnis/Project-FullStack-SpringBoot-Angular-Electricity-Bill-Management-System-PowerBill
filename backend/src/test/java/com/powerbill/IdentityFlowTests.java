package com.powerbill;

import static org.assertj.core.api.Assertions.assertThat;
import java.time.Duration;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.JsonNode;

class IdentityFlowTests extends IntegrationTestSupport {
    @Autowired StringRedisTemplate redis;

    @Test
    void registersOwnsAndUpdatesOnlyTheAuthenticatedCustomerAccount() throws Exception {
        String email = "ananya@example.test";
        var bad = call("POST", "/auth/register", registration(email, "123"), null, null);
        assertThat(bad.statusCode()).isEqualTo(400);
        assertThat(json(bad).path("fieldErrors").has("mobileNumber")).isTrue();

        var registered = registerFromNewClient(email, "9876543210");
        assertThat(registered.statusCode()).withFailMessage(registered.body()).isEqualTo(202);
        assertThat(registered.body()).doesNotContain(CUSTOMER_PASSWORD, "passwordHash", "password_hash");

        // An unverified customer cannot sign in, even with the right password. Sign-in attempts resend the link at
        // most every 15 minutes, so knowing the password does not let anyone flood the address with emails.
        for (int attempt = 0; attempt < 3; attempt++) {
            var early = call("POST", "/auth/login", Map.of("email", email, "password", CUSTOMER_PASSWORD), null, null);
            assertThat(early.statusCode()).withFailMessage(early.body()).isEqualTo(403);
            assertThat(json(early).path("detail").asText()).contains("Verify your email");
        }
        assertThat(db.sql("SELECT count(*) FROM email_verification_tokens t JOIN users u ON u.id=t.user_id"
                + " WHERE u.email=?").param(email).query(Long.class).single()).isOne();
        assertThat(call("POST", "/auth/login", Map.of("email", email, "password", "wrong-password-123"), null, null)
                .statusCode()).isEqualTo(401);

        // Registering an address that already has an account answers exactly the same and emails the owner instead.
        var again = registerFromNewClient(email, "9876543210");
        assertThat(again.statusCode()).isEqualTo(202);
        assertThat(again.body()).isEqualTo(registered.body());
        assertThat(mailArrived(email, "Someone tried to create a GridIQ account")).isTrue();
        assertThat(db.sql("SELECT count(*) FROM users WHERE email=?").param(email).query(Long.class).single()).isOne();

        // The link verifies the address only with the account's password, so whoever owns the inbox cannot
        // unknowingly activate an account that someone else registered with a password of their own.
        String link = mailToken(email, "Welcome to PowerBill GridIQ");
        var wrong = call("POST", "/auth/verify-email", Map.of("token", link, "password", "someone-elses-pass"),
                null, null);
        assertThat(wrong.statusCode()).withFailMessage(wrong.body()).isEqualTo(400);
        assertThat(json(wrong).path("detail").asText()).contains("not the password");
        assertThat(db.sql("SELECT email_verified FROM users WHERE email=?").param(email).query(Boolean.class).single())
                .isFalse();
        var verify = Map.of("token", link, "password", CUSTOMER_PASSWORD);
        var verified = call("POST", "/auth/verify-email", verify, null, null);
        assertThat(verified.statusCode()).withFailMessage(verified.body()).isEqualTo(204);
        assertThat(call("POST", "/auth/verify-email", verify, null, null).statusCode()).isEqualTo(400);
        String owner = token(login(email, CUSTOMER_PASSWORD));
        var data = json(call("GET", "/consumers/me", null, owner, null));
        assertThat(data.path("account").path("accountType").asText()).isEqualTo("RESIDENTIAL");
        assertThat(data.path("premises").size()).isEqualTo(1);
        assertThat(data.path("meters").size()).isEqualTo(1);
        String meter = data.path("meters").get(0).path("id").asText();
        String other = token(login("customer01@demo.powerbill.invalid", DEMO_PASSWORD));

        assertThat(call("GET", "/meters/" + meter, null, owner, null).statusCode()).isEqualTo(200);
        assertThat(call("GET", "/meters/" + meter, null, other, null).statusCode()).isEqualTo(404);
        assertThat(call("GET", "/meters/" + meter, null, null, null).statusCode()).isEqualTo(401);
        assertThat(call("GET", "/ops/consumers", null, owner, null).statusCode()).isEqualTo(403);
        assertThat(json(call("GET", "/consumers/me/meters", null, owner, null)).size()).isEqualTo(1);

        var update = Map.of("billingEmail", "billing@example.test", "mobileNumber", "9876543210",
                "monthlyBudgetInr", 1300.25, "version", 0);
        assertThat(call("PUT", "/consumers/me", update, owner, null).statusCode()).isEqualTo(200);
        assertThat(call("PUT", "/consumers/me", update, owner, null).statusCode()).isEqualTo(409);

        String hash = db.sql("SELECT password_hash FROM users WHERE email=?").param(email).query(String.class).single();
        assertThat(hash).startsWith("$argon2id$").doesNotContain(CUSTOMER_PASSWORD);
        assertThat(json(call("GET", "/auth/me", null, owner, null)).path("emailVerified").asBoolean()).isTrue();
    }

    @Test
    void ratesLimitEachForwardedClientSeparately() throws Exception {
        // The test client connects over loopback, which is trusted as a proxy by default, like Nginx in Compose.
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        for (int attempt = 0; attempt < 3; attempt++) {
            var accepted = registerAs("rate-" + suffix + "-" + attempt + "@example.test", "203.0.113.10");
            assertThat(accepted.statusCode()).withFailMessage(accepted.body()).isEqualTo(202);
        }
        // The fourth sign-up from the same client is refused, but a different client behind the same proxy is not.
        assertThat(registerAs("rate-" + suffix + "-3@example.test", "203.0.113.10").statusCode()).isEqualTo(429);
        assertThat(registerAs("rate-" + suffix + "-4@example.test", "203.0.113.11").statusCode()).isEqualTo(202);
    }

    private HttpResponse<String> registerAs(String email, String client) throws Exception {
        return call("POST", "/auth/register", registration(email, "9876512345"), null, null,
                Map.of("X-Forwarded-For", client));
    }

    @Test
    void rotatesCookiesAndRevokesTheSessionFamilyOnReuse() throws Exception {
        var initial = login("customer02@demo.powerbill.invalid", DEMO_PASSWORD);
        String originalCookie = cookie(initial);
        assertThat(initial.headers().firstValue("Set-Cookie").orElseThrow()).contains("HttpOnly", "SameSite=Lax");
        assertThat(initial.body()).doesNotContain("refreshToken", originalCookie.substring(originalCookie.indexOf('=') + 1));
        var replacement = call("POST", "/auth/refresh", null, null, originalCookie);
        assertThat(replacement.statusCode()).withFailMessage(replacement.body()).isEqualTo(200);
        String newCookie = cookie(replacement);
        assertThat(newCookie).isNotEqualTo(originalCookie);

        var reused = call("POST", "/auth/refresh", null, null, originalCookie);
        assertThat(reused.statusCode()).isEqualTo(401);
        assertThat(call("POST", "/auth/refresh", null, null, newCookie).statusCode()).isEqualTo(401);
        assertThat(call("GET", "/auth/me", null, token(replacement), null).statusCode()).isEqualTo(401);
        assertThat(call("POST", "/auth/logout", null, null, null).statusCode()).isEqualTo(403);

        var fresh = login("customer02@demo.powerbill.invalid", DEMO_PASSWORD);
        assertThat(call("POST", "/auth/logout", null, null, cookie(fresh)).statusCode()).isEqualTo(204);
        assertThat(call("GET", "/auth/me", null, token(fresh), null).statusCode()).isEqualTo(401);
    }

    /** Three times as many sign-outs as the pool has connections: each may use only the connection it already holds. */
    @Test
    void manySimultaneousSignOutsDoNotExhaustTheConnectionPool() throws Exception {
        var sessions = new ArrayList<HttpResponse<String>>();
        for (int i = 0; i < 30; i++) {
            // Every sign-in comes from its own client address, so the login rate limit does not apply.
            var session = call("POST", "/auth/login", Map.of("email",
                    "customer%02d@demo.powerbill.invalid".formatted(5 + i % 10), "password", DEMO_PASSWORD), null, null,
                    Map.of("X-Forwarded-For", "192.0.2." + (i + 1)));
            assertThat(session.statusCode()).withFailMessage(session.body()).isEqualTo(200);
            trustCachedAuthState();
            assertThat(call("GET", "/auth/me", null, token(session), null).statusCode()).isEqualTo(200);
            sessions.add(session);
        }

        var signOuts = new ArrayList<CompletableFuture<HttpResponse<String>>>();
        for (var session : sessions) {
            signOuts.add(client.sendAsync(request("POST", "/auth/logout", null, null, cookie(session), Map.of()),
                    HttpResponse.BodyHandlers.ofString()));
        }
        CompletableFuture.allOf(signOuts.toArray(CompletableFuture[]::new)).get(10, TimeUnit.SECONDS);

        assertThat(signOuts).allSatisfy(signOut -> assertThat(signOut.join().statusCode()).isEqualTo(204));
        for (int i = 0; i < sessions.size(); i++) {
            String token = token(sessions.get(i));
            String claims = new String(Base64.getUrlDecoder().decode(token.split("\\.")[1]), StandardCharsets.UTF_8);
            String family = json.readTree(claims).path("sid").asText();
            assertThat(db.sql("SELECT count(*) FROM refresh_tokens WHERE family_id=? AND revoked_at IS NULL")
                    .param(UUID.fromString(family)).query(Long.class).single()).isZero();
            assertThat(redis.getExpire("gridiq:auth:revoked:" + family, TimeUnit.DAYS)).isBetween(6L, 7L);
            assertThat(redis.hasKey("gridiq:auth:family:" + family)).isFalse();
            assertThat(call("GET", "/auth/me", null, token, null).statusCode()).isEqualTo(401);
            assertThat(call("POST", "/auth/refresh", null, null, cookie(sessions.get(i)),
                    Map.of("X-Forwarded-For", "192.0.2." + (i + 1))).statusCode()).isEqualTo(401);
        }
    }

    @Test
    void filtersStaffDirectoryAndAuditsMutationsWithRoleChecks() throws Exception {
        String support = token(login("support@demo.powerbill.invalid", DEMO_PASSWORD));
        String field = token(login("field@demo.powerbill.invalid", DEMO_PASSWORD));
        String admin = token(login("admin@demo.powerbill.invalid", DEMO_PASSWORD));
        var search = call("GET", "/ops/consumers?q=demo&status=ACTIVE&type=COMMERCIAL&size=2",
                null, support, null);
        assertThat(search.statusCode()).withFailMessage(search.body()).isEqualTo(200);
        var page = json(search);
        assertThat(page.path("totalElements").asInt()).isEqualTo(4);
        assertThat(page.path("content").size()).isEqualTo(2);
        assertThat(call("GET", "/ops/consumers", null, field, null).statusCode()).isEqualTo(403);
        assertThat(call("GET", "/ops/audit", null, support, null).statusCode()).isEqualTo(403);

        // Suspend an account made for this test. Suspending a shared demo account broke whichever later test
        // used it, depending on the run order.
        String customer = registerVerified("suspension-check@example.test", "9876500001");
        var account = json(call("GET", "/consumers/me", null, customer, null)).path("account");
        assertThat(account.path("status").asText()).isEqualTo("ACTIVE");
        String path = "/ops/consumers/" + account.path("id").asText();
        var changed = call("PATCH", path + "/status",
                Map.of("status", "SUSPENDED", "version", account.path("version").asLong()), support, null);
        assertThat(changed.statusCode()).withFailMessage(changed.body()).isEqualTo(200);
        assertThat(json(changed).path("status").asText()).isEqualTo("SUSPENDED");
        // A suspended account cannot turn auto-pay on, but can still turn it off.
        long version = json(changed).path("version").asLong();
        var refused = call("PATCH", "/consumers/me/auto-pay", Map.of("enabled", true, "version", version), customer,
                null);
        assertThat(refused.statusCode()).withFailMessage(refused.body()).isEqualTo(409);
        assertThat(refused.body()).contains("only be turned on while the account is active");
        var off = call("PATCH", "/consumers/me/auto-pay", Map.of("enabled", false, "version", version), customer, null);
        assertThat(off.statusCode()).withFailMessage(off.body()).isEqualTo(200);
        for (int i = 0; i < 25; i++) {
            var audit = call("GET", "/ops/audit?size=100", null, admin, null);
            assertThat(audit.statusCode()).isEqualTo(200);
            if (audit.body().contains("CONSUMER_STATUS_CHANGED")) {
                assertThat(audit.body()).contains("phase2-integration");
                // Entries carry the recorded change set and who made it.
                for (JsonNode entry : json(audit).path("content")) {
                    if (entry.path("action").asText().equals("CONSUMER_STATUS_CHANGED")) {
                        assertThat(entry.path("afterState").isObject()).isTrue();
                        assertThat(entry.path("actorEmail").asText()).endsWith("@demo.powerbill.invalid");
                        assertThat(entry.path("actorName").asText()).isNotBlank();
                    }
                }
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("The audit event never reached the audit log");
    }

    @Test
    void ingestsHourlyDataAndPricesAFullMeterHistory() throws Exception {
        String email = "metering@example.test";
        String customer = registerVerified(email, "9876543210");
        String testMeter = json(call("GET", "/consumers/me/meters", null, customer, null)).get(0).path("id").asText();
        String billing = token(login("billing@demo.powerbill.invalid", DEMO_PASSWORD));
        String other = token(login("customer05@demo.powerbill.invalid", DEMO_PASSWORD));
        var start = LocalDate.of(2025, 5, 1).atStartOfDay(ZoneId.of("Asia/Kolkata")).toInstant();
        var end = start.plus(Duration.ofDays(1));
        var readings = java.util.List.of(
                Map.of("start", start.toString(), "importKwh", 1.25, "exportKwh", 0),
                Map.of("start", start.plusSeconds(3600).toString(), "importKwh", 2.75, "exportKwh", 0),
                Map.of("start", end.minusSeconds(3600).toString(), "importKwh", 15, "exportKwh", 0),
                Map.of("start", end.toString(), "importKwh", 2, "exportKwh", 0));
        String path = "/meters/" + testMeter;
        assertThat(call("POST", path + "/readings", readings, customer, null).statusCode()).isEqualTo(403);
        var ingest = call("POST", path + "/readings", readings, billing, null);
        assertThat(ingest.statusCode()).withFailMessage(ingest.body()).isEqualTo(200);
        assertThat(json(ingest).path("inserted").asInt()).isEqualTo(4);
        assertThat(json(ingest).path("flagged").asInt()).isEqualTo(1);
        assertThat(json(call("POST", path + "/readings", readings, billing, null)).path("duplicates").asInt())
                .isEqualTo(4);

        String range = "?from=" + start + "&to=" + end;
        var daily = call("GET", path + "/readings" + range + "&granularity=daily", null, customer, null);
        assertThat(daily.statusCode()).withFailMessage(daily.body()).isEqualTo(200);
        JsonNode totals = json(daily).get(0);
        assertThat(totals.path("importKwh").decimalValue()).isEqualByComparingTo("4");
        assertThat(totals.path("flaggedIntervals").asInt()).isEqualTo(1);
        var xml = call("GET", path + "/export/green-button" + range, null, customer, null);
        assertThat(xml.statusCode()).isEqualTo(200);
        assertThat(xml.body()).contains("http://naesb.org/espi", "<espi:value>12500</espi:value>")
                .doesNotContain(testMeter, "<espi:value>150000</espi:value>");
        assertThat(call("GET", path + "/export/csv" + range, null, other, null).statusCode()).isEqualTo(404);
        var csv = call("GET", path + "/export/csv" + range, null, customer, null);
        assertThat(csv.body().lines().count()).isEqualTo(3);
        assertThat(call("GET", "/ops/anomalies?status=OPEN", null, billing, null).body()).contains("SPIKE");

        var meters = json(call("GET", "/consumers/me/meters", null, other, null));
        var demo = meters.get(0).path("id").asText();
        var month = YearMonth.now(ZoneId.of("Asia/Kolkata")).minusMonths(1).toString();
        var input = Map.of("meterId", demo, "month", month, "loadShiftPct", 30, "rooftopSolarKw", 1.5,
                "installedCostInr", 50000);
        var simulated = call("POST", "/tariffs/simulate", input, other, null);
        assertThat(simulated.statusCode()).withFailMessage(simulated.body()).isEqualTo(200);
        var quote = json(simulated);
        assertThat(quote.path("projected").path("totalInr").decimalValue())
                .isLessThan(quote.path("baseline").path("totalInr").decimalValue());
        assertThat(quote.path("annualizedSavingsInr").decimalValue()).isGreaterThan(BigDecimal.ZERO);
        assertThat(call("POST", "/tariffs/simulate", input, customer, null).statusCode()).isEqualTo(404);
    }

    @Test
    void limitsRepeatedLoginAttemptsAndKeepsTheResetResponseGeneric() throws Exception {
        String email = "customer03@demo.powerbill.invalid";
        for (int i = 0; i < 5; i++) {
            var rejected = call("POST", "/auth/login", Map.of("email", email, "password", "incorrect"), null, null);
            assertThat(rejected.statusCode()).withFailMessage(rejected.body()).isEqualTo(401);
        }
        var throttled = call("POST", "/auth/login", Map.of("email", email, "password", DEMO_PASSWORD), null, null);
        assertThat(throttled.statusCode()).withFailMessage(throttled.body()).isEqualTo(429);
        assertThat(throttled.headers().firstValue("Retry-After")).isPresent();

        String resetEmail = "customer04@demo.powerbill.invalid";
        var old = login(resetEmail, DEMO_PASSWORD);
        for (String target : new String[]{ resetEmail, "unregistered@example.test" }) {
            var requested = call("POST", "/auth/forgot-password", Map.of("email", target), null, null);
            assertThat(requested.statusCode()).isEqualTo(202);
            assertThat(requested.body()).isEmpty();
        }
        var reset = Map.of("token", mailToken(resetEmail, "Reset your GridIQ password"), "password", CUSTOMER_PASSWORD);
        assertThat(call("POST", "/auth/reset-password", reset, null, null).statusCode()).isEqualTo(204);
        assertThat(call("POST", "/auth/reset-password", reset, null, null).statusCode()).isEqualTo(400);
        assertThat(call("GET", "/auth/me", null, token(old), null).statusCode()).isEqualTo(401);
        assertThat(login(resetEmail, CUSTOMER_PASSWORD).statusCode()).isEqualTo(200);
    }
}
