package com.powerbill.analytics.internal;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

import com.powerbill.common.LazyRedisBuckets;
import io.github.bucket4j.BucketConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Per-user token buckets in Redis for the AI endpoints. Bucket4j updates each bucket atomically with
 * compare-and-swap, so concurrent requests from one user can never exceed the limit.
 */
@Component
class AiThrottle {
    static final int ASSISTANT_PER_MINUTE = 20;
    static final int FORECAST_PER_MINUTE = 30;
    private static final Duration MINUTE = Duration.ofMinutes(1);
    private final LazyRedisBuckets buckets;

    AiThrottle(LettuceConnectionFactory redis) {
        buckets = new LazyRedisBuckets(redis, MINUTE);
    }

    /** Takes one request from the user's bucket for the operation, or fails with 429 and a Retry-After header. */
    void acquire(String operation, UUID user, int perMinute) {
        byte[] key = ("gridiq:ai:limit:" + operation + ":" + user).getBytes(StandardCharsets.UTF_8);
        var configuration = BucketConfiguration.builder()
                .addLimit(limit -> limit.capacity(perMinute).refillIntervally(perMinute, MINUTE)).build();
        long retryAfter;
        try {
            var probe = buckets.get().getProxy(key, () -> configuration).tryConsumeAndReturnRemaining(1);
            if (probe.isConsumed()) {
                return;
            }
            retryAfter = Math.max(1, Duration.ofNanos(probe.getNanosToWaitForRefill()).plusMillis(999).toSeconds());
        } catch (RuntimeException error) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "The assistant is temporarily unavailable.");
        }
        throw new TooManyRequests(retryAfter);
    }

    static final class TooManyRequests extends ResponseStatusException {
        private final HttpHeaders headers = new HttpHeaders();

        TooManyRequests(long seconds) {
            super(HttpStatus.TOO_MANY_REQUESTS, "Too many assistant requests. Try again shortly.");
            headers.set(HttpHeaders.RETRY_AFTER, Long.toString(seconds));
        }

        @Override
        public HttpHeaders getHeaders() {
            return headers;
        }
    }
}
