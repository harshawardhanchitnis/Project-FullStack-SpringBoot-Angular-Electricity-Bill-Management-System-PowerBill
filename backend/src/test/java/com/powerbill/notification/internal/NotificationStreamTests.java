package com.powerbill.notification.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.mock.web.MockAsyncContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** The limit on open streams per user. */
class NotificationStreamTests {
    private final NotificationStream stream = new NotificationStream();
    private final UUID user = UUID.randomUUID();
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new Endpoint())
            .setMessageConverters(new StringHttpMessageConverter(), new JacksonJsonHttpMessageConverter()).build();

    @Test
    void theSixthStreamTellsTheOldestItWasReplacedAndCompletesIt() throws Exception {
        var results = new ArrayList<MvcResult>();
        for (int i = 0; i < 5; i++) {
            results.add(open());
        }
        assertThat(results).allSatisfy(result -> assertOpen(result));

        results.add(open());

        var oldest = results.removeFirst();
        assertThat(oldest.getResponse().getContentAsString())
                .isEqualTo("event:ready\ndata: {\"unread\":3}\n\nevent:replaced\ndata: {}\n\n");
        // Without a timeout: fails unless the stream has already completed.
        assertThat(oldest.getAsyncResult(0)).isNull();
        assertThat(results).allSatisfy(result -> assertOpen(result));
        assertThat(stream.openStreams()).isEqualTo(5);
    }

    @Test
    void anOldestStreamThatCannotBeCompletedDoesNotFailTheNewOne() throws Exception {
        var oldest = (MockAsyncContext) open().getRequest().getAsyncContext();
        // Tomcat refuses the dispatch like this when the request is already ending.
        oldest.addDispatchHandler(() -> {
            throw new IllegalStateException("already ending");
        });
        for (int i = 0; i < 4; i++) {
            open();
        }

        assertOpen(open());
        assertThat(stream.openStreams()).isEqualTo(5);
    }

    @Test
    void streamsOpenedTogetherStayWithinTheLimit() throws Exception {
        try (var threads = Executors.newFixedThreadPool(4)) {
            for (int round = 0; round < 5000; round++) {
                var together = UUID.randomUUID();
                var stream = new NotificationStream();
                IntStream.range(0, 5).forEach(i -> stream.open(together, 0));
                var ready = new AtomicInteger();
                var opened = IntStream.range(0, 4).mapToObj(i -> threads.submit((Callable<SseEmitter>) () -> {
                    // Spinning starts all four within a microsecond or so, close enough to meet in the limit check.
                    ready.incrementAndGet();
                    while (ready.get() < 4) {
                        Thread.onSpinWait();
                    }
                    return stream.open(together, 0);
                })).toList();
                for (var each : opened) {
                    each.get(10, TimeUnit.SECONDS);
                }
                assertThat(stream.openStreams()).isBetween(1, 5);
            }
        }
    }

    private MvcResult open() throws Exception {
        return mvc.perform(MockMvcRequestBuilders.get("/stream").accept(MediaType.TEXT_EVENT_STREAM)).andReturn();
    }

    private static void assertOpen(MvcResult result) throws Exception {
        assertThat(result.getResponse().getContentAsString()).isEqualTo("event:ready\ndata: {\"unread\":3}\n\n");
        assertThatIllegalStateException().isThrownBy(() -> result.getAsyncResult(0));
    }

    @RestController
    private final class Endpoint {
        @GetMapping("/stream")
        SseEmitter stream() {
            return stream.open(user, 3);
        }
    }
}
