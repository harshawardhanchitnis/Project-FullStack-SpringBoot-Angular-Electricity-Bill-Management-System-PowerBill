package com.powerbill.notification.internal;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * A row of {@code notifications} (migration V5), the one table in the Core API mapped with JPA. Flyway owns the
 * schema and Hibernate only validates this mapping against it.
 *
 * <p>Rows are created by {@link NotificationRepository#insertIfAbsent}, which keeps the table's per-user dedupe key
 * atomic. After that only the read flag changes, so every other column is mapped as not updatable. The recipient is
 * kept as an ID rather than an association, because users belong to the identity module. The table has no version
 * column: the only update sets a flag to {@code true}, so concurrent updates cannot conflict.
 */
@Entity
@Table(name = "notifications")
class Notification {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "channel", nullable = false, updatable = false)
    private String channel;

    @Column(name = "category", nullable = false, updatable = false)
    private String category;

    @Column(name = "title", nullable = false, updatable = false, length = 160)
    private String title;

    @Column(name = "message", nullable = false, updatable = false, length = 1000)
    private String message;

    @Column(name = "link", updatable = false, length = 200)
    private String link;

    /** Written for operators and future clients; the inbox does not return it. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "metadata", nullable = false, updatable = false)
    private Map<String, Object> metadata;

    @Column(name = "dedupe_key", updatable = false, length = 120)
    private String dedupeKey;

    @Column(name = "is_read", nullable = false)
    private boolean read;

    /** Set by the database ({@code DEFAULT now()}), so rows written in one transaction share a timestamp. */
    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private Instant createdAt;

    /** For JPA. New rows go through {@link NotificationRepository#insertIfAbsent}. */
    protected Notification() {}

    void markRead() {
        read = true;
    }

    UUID id() {
        return id;
    }

    UUID userId() {
        return userId;
    }

    String channel() {
        return channel;
    }

    Map<String, Object> metadata() {
        return metadata;
    }

    String dedupeKey() {
        return dedupeKey;
    }

    boolean isRead() {
        return read;
    }

    Instant createdAt() {
        return createdAt;
    }

    /** The inbox and live-stream form. PostgreSQL returns {@code timestamptz} in UTC, and so does this. */
    NotificationView view() {
        return new NotificationView(id, category, title, message, link, read, createdAt.atOffset(ZoneOffset.UTC));
    }
}
