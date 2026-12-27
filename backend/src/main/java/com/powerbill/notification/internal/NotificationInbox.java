package com.powerbill.notification.internal;

import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.stream.Collectors;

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
    /** Users per statement in {@link #addAll}: few round trips, while each array and result stays small. */
    static final int CHUNK = 1_000;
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

    /**
     * Stores the same in-app notification for every user who does not already have one with this dedupe key. Returns
     * the created ones, each with the user's unread count including it. Users are handled in ID order, so two calls
     * whose users overlap take their row locks in the same order and cannot deadlock.
     */
    @Transactional
    List<NotificationFanout.Message> addAll(Collection<UUID> users, String category, String title, String message,
            String link, Map<String, Object> metadata, String dedupeKey) {
        String metadataJson = json.writeValueAsString(metadata);
        var added = new ArrayList<NotificationFanout.Message>();
        UUID[] ordered = users.stream().distinct().sorted().toArray(UUID[]::new);
        for (int start = 0; start < ordered.length; start += CHUNK) {
            UUID[] chunk = Arrays.copyOfRange(ordered, start, Math.min(start + CHUNK, ordered.length));
            var created = notifications.insertAllIfAbsent(chunk, IN_APP, category, title, message, link, metadataJson,
                    dedupeKey);
            if (created.isEmpty()) {
                continue;
            }
            var recipients = created.stream().map(NotificationRepository.Created::getUserId).toArray(UUID[]::new);
            var unread = notifications.countUnread(recipients, IN_APP).stream().collect(Collectors.toMap(
                    NotificationRepository.Unread::getUserId, NotificationRepository.Unread::getUnread));
            for (var row : created) {
                added.add(new NotificationFanout.Message(row.getUserId(), new NotificationView(row.getId(), category,
                        title, message, link, false, row.getCreatedAt().atOffset(ZoneOffset.UTC)),
                        Math.toIntExact(unread.get(row.getUserId()))));
            }
        }
        return added;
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
