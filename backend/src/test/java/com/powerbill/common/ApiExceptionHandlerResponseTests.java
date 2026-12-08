package com.powerbill.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;

/** How error responses are finished: correlation ID, hidden 5xx details, no-store caching and log redaction. */
class ApiExceptionHandlerResponseTests {
    private final ApiExceptionHandler handler = new ApiExceptionHandler();

    @Test
    void unexpectedServerErrorsLoseTheirDetailAndGainTheCorrelationId() {
        var problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_GATEWAY, "Upstream rejected ananya@example.test");

        var response = handler.createResponseEntity(problem, new HttpHeaders(), HttpStatus.BAD_GATEWAY,
                request("corr-502"));

        assertThat(problem.getDetail()).isEqualTo("The server could not complete the request.");
        assertThat(problem.getProperties()).containsEntry("correlationId", "corr-502");
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
    }

    @Test
    void deliberateUnavailabilityAndClientErrorsKeepTheirDetail() {
        var unavailable = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, "Try again shortly.");
        var invalid = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Bad paging.");

        handler.createResponseEntity(unavailable, new HttpHeaders(), HttpStatus.SERVICE_UNAVAILABLE, request("a"));
        handler.createResponseEntity(invalid, new HttpHeaders(), HttpStatus.BAD_REQUEST, request("b"));

        assertThat(unavailable.getDetail()).isEqualTo("Try again shortly.");
        assertThat(invalid.getDetail()).isEqualTo("Bad paging.");
    }

    @Test
    void bodiesThatAreNotProblemsOrRequestsThatAreNotServletRequestsPassThrough() {
        var problem = ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "Kept as is.");

        var plain = handler.createResponseEntity("plain body", new HttpHeaders(), HttpStatus.INTERNAL_SERVER_ERROR,
                request("c"));
        handler.createResponseEntity(problem, new HttpHeaders(), HttpStatus.INTERNAL_SERVER_ERROR,
                mock(WebRequest.class));

        assertThat(plain.getBody()).isEqualTo("plain body");
        assertThat(plain.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(problem.getDetail()).isEqualTo("Kept as is.");
        assertThat(problem.getProperties() == null ? java.util.Map.of() : problem.getProperties())
                .doesNotContainKey("correlationId");
    }

    @Test
    void redactionHandlesMissingMessagesAndStopsAfterFiveCauses() {
        Throwable chain = new IllegalStateException("level 7");
        for (int level = 6; level >= 0; level--) {
            chain = new RuntimeException(level == 3 ? null : "level " + level, chain);
        }

        Throwable logged = ApiExceptionHandler.redacted(chain, 0);

        int depth = 0;
        for (Throwable current = logged; current != null; current = current.getCause()) {
            if (depth == 3) {
                assertThat(current.getMessage()).isEqualTo("java.lang.RuntimeException");
            }
            depth++;
        }
        assertThat(depth).isEqualTo(6);
    }

    @Test
    void rateLimitBucketsRefuseAClusterOrMissingRedisClient() {
        var buckets = new LazyRedisBuckets(mock(LettuceConnectionFactory.class), Duration.ofMinutes(1));

        assertThatThrownBy(buckets::get).isInstanceOf(IllegalStateException.class)
                .hasMessage("Rate limiting requires a standalone Redis client.");
    }

    private static ServletWebRequest request(String correlationId) {
        var request = new MockHttpServletRequest("GET", "/api/v1/test");
        request.setAttribute(CorrelationIdFilter.ATTRIBUTE, correlationId);
        return new ServletWebRequest(request);
    }
}
