package com.powerbill.notification.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.json.JsonMapper;

/** The Redis messages for one and for many live notifications, and local delivery when Redis is down. */
class NotificationFanoutTests {
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final NotificationStream stream = mock(NotificationStream.class);
    private final NotificationFanout fanout = new NotificationFanout(redis, JsonMapper.builder().build(), stream);

    @Test
    void publishesManyInBatchesThatEveryInstanceDelivers() {
        var messages = messages(NotificationFanout.BATCH + 1);
        fanout.publishAll(messages);

        var bodies = ArgumentCaptor.forClass(String.class);
        verify(redis, times(2)).convertAndSend(eq(NotificationFanout.CHANNEL), bodies.capture());
        verifyNoInteractions(stream);
        bodies.getAllValues().forEach(fanout::receive);
        assertDelivered(messages);
    }

    @Test
    void publishesOneAsASingleMessage() {
        var message = messages(1).getFirst();
        fanout.publish(message.userId(), message.notification(), message.unread());

        var body = ArgumentCaptor.forClass(String.class);
        verify(redis).convertAndSend(eq(NotificationFanout.CHANNEL), body.capture());
        assertThat(body.getValue()).startsWith("{");
        fanout.receive(body.getValue());
        assertDelivered(List.of(message));
    }

    @Test
    void deliversLocallyWhenRedisIsDown() {
        when(redis.convertAndSend(anyString(), anyString())).thenThrow(new RedisConnectionFailureException("down"));
        var messages = messages(NotificationFanout.BATCH + 1);
        fanout.publishAll(messages);
        assertDelivered(messages);
    }

    @Test
    void ignoresMalformedMessagesAndPublishesNothingForAnEmptyList() {
        fanout.receive("[{\"userId\":");
        fanout.receive("[{}]");
        fanout.receive("{}");
        fanout.publishAll(List.of());
        verifyNoInteractions(stream, redis);
    }

    private void assertDelivered(List<NotificationFanout.Message> messages) {
        for (var message : messages) {
            verify(stream).push(message.userId(), message.notification(), message.unread());
        }
        verifyNoMoreInteractions(stream);
    }

    private static List<NotificationFanout.Message> messages(int count) {
        var createdAt = OffsetDateTime.of(2026, 1, 2, 3, 4, 5, 123_456_000, ZoneOffset.UTC);
        return IntStream.rangeClosed(1, count).mapToObj(unread -> new NotificationFanout.Message(UUID.randomUUID(),
                new NotificationView(UUID.randomUUID(), "OUTAGE", "Feeder trip", "Status: investigating.",
                        "/app/support", false, createdAt), unread)).toList();
    }
}
