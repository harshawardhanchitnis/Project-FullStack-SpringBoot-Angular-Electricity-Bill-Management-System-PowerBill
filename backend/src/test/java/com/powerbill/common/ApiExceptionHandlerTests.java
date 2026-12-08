package com.powerbill.common;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ApiExceptionHandlerTests {

    @Test
    void redactsPersonalDataButKeepsTheStackTraceAndCauses() {
        var cause = new IllegalStateException("Key (email)=(ananya@example.test) already exists");
        var error = new RuntimeException("Insert failed for mobile 9876543210", cause);

        Throwable logged = ApiExceptionHandler.redacted(error, 0);

        assertThat(logged.getMessage()).isEqualTo("java.lang.RuntimeException: Insert failed for mobile [number]");
        assertThat(logged.getCause().getMessage()).doesNotContain("ananya@example.test").contains("=([redacted])");
        assertThat(logged.getStackTrace()).isEqualTo(error.getStackTrace());
        assertThat(logged.getCause().getStackTrace()).isEqualTo(cause.getStackTrace());
    }

    @Test
    void stripsLineBreaksAndControlCharactersFromLoggedValues() {
        assertThat(ApiExceptionHandler.forLog("/api/v1/bills\r\nINFO forged entry\t\u0007"))
                .isEqualTo("/api/v1/bills__INFO forged entry__");
        assertThat(ApiExceptionHandler.forLog("/api/v1/consumers/é ₹ 42?q=a%0A"))
                .isEqualTo("/api/v1/consumers/é ₹ 42?q=a%0A");
        assertThat(ApiExceptionHandler.forLog(null)).isNull();
        Throwable logged = ApiExceptionHandler.redacted(new IllegalArgumentException("bad\ninput"), 0);
        assertThat(logged.getMessage()).isEqualTo("java.lang.IllegalArgumentException: bad_input");
    }
}
