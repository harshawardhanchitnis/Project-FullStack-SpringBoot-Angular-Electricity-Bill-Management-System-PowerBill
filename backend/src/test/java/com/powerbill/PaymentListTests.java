package com.powerbill;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Payment lists show each payment exactly as {@code GET /payments/{id}} does, at a fixed cost in SQL statements. */
class PaymentListTests extends IntegrationTestSupport {
    private static final List<String> INTERNAL_COLUMNS =
            List.of("requestHash", "idempotencyKey", "initiatedBy", "consumerAccountId", "version");

    @Test
    void listsAPageOfPaymentsWithAllocationsInTheSameNumberOfStatementsWhateverThePageSize() throws Exception {
        String billing = demoToken("billing");
        trustCachedAuthState(); // or checking the session adds two statements
        assertThat(call("GET", "/ops/payments?size=1", null, billing, null).statusCode()).isEqualTo(200); // warm-up
        var statementsBySize = new LinkedHashMap<Integer, List<String>>();
        for (int size : new int[] {1, 5, 20}) {
            String requestId = "payment-list-" + size + "-" + UUID.randomUUID();
            StatementRecorder.watch(requestId);
            var response = call("GET", "/ops/payments?size=" + size, null, billing, null,
                    Map.of("X-Request-Id", requestId));
            var statements = StatementRecorder.stop(requestId);
            assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(200);

            var page = json(response);
            assertThat(page.path("content").size()).isEqualTo(size);
            for (JsonNode payment : page.path("content")) {
                assertThat(payment.path("allocations").size()).isPositive();
            }
            assertThat(statements).filteredOn(sql -> sql.contains("payment_allocations"))
                    .withFailMessage("Expected one allocations query for the page, got %s", statements).hasSize(1);
            statementsBySize.put(size, statements);
        }
        // The page, its total and its allocations: three statements, however many payments the page holds.
        var counts = statementsBySize.values().stream().map(List::size).toList();
        assertThat(counts).withFailMessage("Statements per page size: %s", statementsBySize).containsOnly(3);
    }

    @Test
    void listsEachPaymentExactlyAsTheSinglePaymentEndpointShowsIt() throws Exception {
        // Not customer03: IdentityFlowTests locks that sign-in for a minute to test the login limit.
        String customer = demoToken("customer07");
        String billing = demoToken("billing");
        // A checkout for two bills puts a payment with several allocations on the page, so their order is compared too.
        var open = new ArrayList<String>();
        for (JsonNode bill : json(call("GET", "/bills?size=50", null, customer, null)).path("content")) {
            if (bill.path("principalDue").decimalValue().signum() > 0) {
                open.add(bill.path("id").asText());
            }
        }
        assertThat(open.size()).withFailMessage("customer07 needs two open bills").isGreaterThanOrEqualTo(2);
        var checkout = call("POST", "/payments/checkout", Map.of("billIds", open.subList(0, 2), "paymentMethod", "UPI"),
                customer, null, Map.of("Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(checkout.statusCode()).withFailMessage(checkout.body()).isEqualTo(201);

        var list = json(call("GET", "/payments?size=20", null, customer, null));
        assertThat(list.size()).isEqualTo(4);
        assertThat(list.path("page").asInt()).isZero();
        assertThat(list.path("size").asInt()).isEqualTo(20);
        assertThat(list.path("totalElements").asLong()).isGreaterThanOrEqualTo(list.path("content").size());
        assertThat(list.path("content").get(0).path("id").asText()).isEqualTo(json(checkout).path("id").asText());
        assertThat(list.path("content").get(0).path("allocations").size()).isEqualTo(2);
        for (JsonNode item : list.path("content")) {
            var single = call("GET", "/payments/" + item.path("id").asText(), null, customer, null);
            assertThat(single.statusCode()).isEqualTo(200);
            assertThat(item).isEqualTo(json(single));
            for (String column : INTERNAL_COLUMNS) {
                assertThat(item.has(column)).withFailMessage("The list exposes %s", column).isFalse();
            }
        }

        // Staff see the same items for the account.
        String accountId = json(call("GET", "/consumers/me", null, customer, null)).path("account").path("id").asText();
        var ops = json(call("GET", "/ops/payments?size=20&accountId=" + accountId, null, billing, null));
        assertThat(ops.path("content")).isEqualTo(list.path("content"));
        assertThat(ops.path("totalElements")).isEqualTo(list.path("totalElements"));
    }
}
