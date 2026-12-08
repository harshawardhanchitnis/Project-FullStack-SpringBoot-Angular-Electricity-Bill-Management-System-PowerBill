package com.powerbill.notification.internal;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;

import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * The in-app inbox: the idempotent insert used by the event listeners, the list, the unread count and the read flags.
 * Transactions are declared here rather than in the controller or the repository. When an event listener calls in, its
 * own transaction is joined, so a notification commits or rolls back with the rest of the listener's work.
 */
@Service
class NotificationInbox {
    static final String IN_APP = "IN_APP";
    private final NotificationRepository notifications;
    private final ObjectMapper json;

    NotificationInbox(NotificationRepository notifications, ObjectMapper json) {
        this.notifications = notifications;
        this.json = json;
    }

    /** Stores an in-app notification unless the user already has one with this dedupe key. */
    @Transactional
    Optional<NotificationView> add(UUID user, String category, String title, String message, String link,
            Map<String, Object> metadata, String dedupeKey) {
        UUID id = UUID.randomUUID();
        if (notifications.insertIfAbsent(id, user, IN_APP, category, title, message, link,
                json.writeValueAsString(metadata), dedupeKey) == 0) {
            return Optional.empty();
        }
        // The insert bypasses the persistence context; reading the row back picks up the database's created_at.
        return notifications.findById(id).map(Notification::view);
    }

    @Transactional(readOnly = true)
    Inbox inbox(UUID user, boolean unreadOnly, int limit) {
        var items = notifications.inbox(user, IN_APP, unreadOnly, Limit.of(limit)).stream().map(Notification::view)
                .toList();
        return new Inbox(items, unread(user));
    }

    @Transactional(readOnly = true)
    int unread(UUID user) {
        return Math.toIntExact(notifications.countByUserIdAndChannelAndReadFalse(user, IN_APP));
    }

    /**
     * Marks one of the user's notifications read and returns their new unread count, or nothing if the user has no
     * notification with this ID. The change is flushed by dirty checking before the count runs.
     */
    @Transactional
    OptionalInt markRead(UUID user, UUID id) {
        var notification = notifications.findByIdAndUserId(id, user);
        if (notification.isEmpty()) {
            return OptionalInt.empty();
        }
        notification.get().markRead();
        return OptionalInt.of(unread(user));
    }

    @Transactional
    int markAllRead(UUID user) {
        return notifications.markAllRead(user);
    }

    record Inbox(List<NotificationView> items, int unread) {}
}
