package com.powerbill.common;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtDecoder;

/**
 * Loads the API's real security rules into a {@code @WebMvcTest} slice of any module. The slice already picks up
 * {@link ApiExceptionHandler} and {@link CorrelationIdFilter}. Requests sign in with the {@code jwt()} post-processor,
 * so the decoder only has to reject bearer tokens.
 */
@TestConfiguration(proxyBeanMethods = false)
@Import(ApiSecurity.class)
public class WebSliceSupport {

    @Bean
    JwtDecoder rejectingJwtDecoder() {
        return token -> {
            throw new BadJwtException("Slice tests sign in with the jwt() post-processor.");
        };
    }
}
