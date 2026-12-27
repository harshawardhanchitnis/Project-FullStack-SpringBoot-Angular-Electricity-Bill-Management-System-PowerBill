package com.powerbill.notification.internal;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Publishes live notifications on a Redis channel that every Core API instance subscribes to, so a customer's
 * stream receives events whichever instance handled the domain event. If Redis is unavailable, the event is
 * delivered to streams on this instance only; the persisted inbox remains complete either way.
 */
@Component
class NotificationFanout {
    static final String CHANNEL = "gridiq:notifications";
    /** Notifications per Redis message in {@link #publishAll}, which keeps each message to a few hundred kilobytes. */
    static final int BATCH = 500;
    private static final Logger LOG = LoggerFactory.getLogger(NotificationFanout.class);
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final NotificationStream stream;

    NotificationFanout(StringRedisTemplate redis, ObjectMapper json, NotificationStream stream) {
        this.redis = redis;
        this.json = json;
        this.stream = stream;
    }

    record Message(UUID userId, NotificationView notification, int unread) {}

    void publish(UUID user, NotificationView notification, int unread) {
        try {
            redis.convertAndSend(CHANNEL, json.writeValueAsString(new Message(user, notification, unread)));
        } catch (DataAccessException | JacksonException error) {
            LOG.debug("Live notification fan-out unavailable; delivering locally ({})", error.getClass().getSimpleName());
            stream.push(user, notification, unread);
        }
    }

    /**
     * Publishes many notifications as JSON arrays of messages, so an outage alert to thousands of customers takes a few
     * Redis round trips instead of one each. Each instance skips the users who have no stream open on it.
     */
    void publishAll(List<Message> messages) {
        for (int start = 0; start < messages.size(); start += BATCH) {
            var batch = messages.subList(start, Math.min(start + BATCH, messages.size()));
            try {
                redis.convertAndSend(CHANNEL, json.writeValueAsString(batch));
            } catch (DataAccessException | JacksonException error) {
                LOG.debug("Live notification fan-out unavailable; delivering locally ({})",
                        error.getClass().getSimpleName());
                batch.forEach(this::push);
            }
        }
    }

    /** Called for every message on the channel, including this instance's own: one notification, or an array of them. */
    void receive(String body) {
        try {
            if (body.startsWith("[")) {
                for (var message : json.readValue(body, Message[].class)) {
                    push(message);
                }
            } else {
                push(json.readValue(body, Message.class));
            }
        } catch (JacksonException error) {
            LOG.warn("Ignored a malformed live notification message");
        }
    }

    private void push(Message message) {
        if (message.userId() != null && message.notification() != null) {
            stream.push(message.userId(), message.notification(), message.unread());
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class Subscription {
        /** Not started with the context: subscribing needs Redis, and the Core API must start without it. */
        @Bean
        RedisMessageListenerContainer notificationListener(RedisConnectionFactory connections, NotificationFanout fanout) {
            var container = new RedisMessageListenerContainer();
            container.setConnectionFactory(connections);
            container.addMessageListener((message, pattern) ->
                    fanout.receive(new String(message.getBody(), StandardCharsets.UTF_8)), new ChannelTopic(CHANNEL));
            container.setAutoStartup(false);
            return container;
        }
    }

    /**
     * Starts the subscription last and stops it first, as part of the context lifecycle, so it also follows a context
     * that is stopped and restarted. If Redis is unreachable, it retries every 10 seconds instead of failing startup;
     * until then, {@link #publish} falls back to local delivery. Once subscribed, the container reconnects on its own.
     */
    @Component
    static class Subscriber implements SmartLifecycle {
        private static final Duration RETRY = Duration.ofSeconds(10);
        private final RedisMessageListenerContainer container;
        private final TaskScheduler scheduler;
        private volatile boolean running;
        private volatile ScheduledFuture<?> retry;

        Subscriber(RedisMessageListenerContainer notificationListener, TaskScheduler scheduler) {
            this.container = notificationListener;
            this.scheduler = scheduler;
        }

        @Override
        public void start() {
            running = true;
            subscribe();
        }

        @Override
        public void stop() {
            running = false;
            if (retry != null) {
                retry.cancel(false);
            }
            container.stop();
        }

        @Override
        public boolean isRunning() {
            return running;
        }

        @Override
        public int getPhase() {
            return Integer.MAX_VALUE;
        }

        private void subscribe() {
            if (!running || container.isRunning()) {
                return;
            }
            try {
                container.start();
                LOG.info("Subscribed to live notification fan-out");
            } catch (RuntimeException error) {
                container.stop();
                LOG.warn("Live notification fan-out unavailable; retrying in {} s ({})", RETRY.toSeconds(),
                        error.getClass().getSimpleName());
                retry = scheduler.schedule(this::subscribe, Instant.now().plus(RETRY));
            }
        }
    }
}
