package com.powerbill.notification.internal;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.NativeQuery;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

/**
 * Spring Data repository for {@link Notification}. It extends the bare {@link Repository} so it offers only these
 * queries: no generic save or delete. Callers supply the transaction ({@link NotificationInbox}).
 */
interface NotificationRepository extends Repository<Notification, UUID> {

    /**
     * Inserts a notification unless the user already has one with this dedupe key, and returns the number of rows
     * inserted (0 or 1). {@code ON CONFLICT DO NOTHING} keeps the check and the insert in one statement, so an event
     * delivered twice cannot create two notifications, and a duplicate never fails on the unique constraint and rolls
     * back the listener's transaction. {@code persist} cannot do that, and an HQL insert binds a JSON parameter by its
     * Java class (as {@code bytea}), so this one statement is native SQL; {@code metadata} is a JSON object as text.
     */
    @Modifying
    @NativeQuery("""
            INSERT INTO notifications(id,user_id,channel,category,title,message,link,metadata,dedupe_key)
            VALUES (:id,:userId,:channel,:category,:title,:message,:link,CAST(:metadata AS jsonb),:dedupeKey)
            ON CONFLICT (user_id,dedupe_key) DO NOTHING
            """)
    int insertIfAbsent(UUID id, UUID userId, String channel, String category, String title, String message,
            String link, String metadata, String dedupeKey);

    /**
     * {@link #insertIfAbsent} for many users at once: one row each, all with the same content, returning only the rows
     * that were created. The users are one {@code uuid[]} parameter, so their number is not limited by PostgreSQL's
     * 65,535 parameters, and rows are inserted in the array's order, which decides the order the locks are taken in.
     */
    @NativeQuery("""
            INSERT INTO notifications(id,user_id,channel,category,title,message,link,metadata,dedupe_key)
            SELECT gen_random_uuid(),r.user_id,:channel,:category,:title,:message,:link,CAST(:metadata AS jsonb),:dedupeKey
            FROM unnest(CAST(:userIds AS uuid[])) WITH ORDINALITY AS r(user_id,position)
            ORDER BY r.position
            ON CONFLICT (user_id,dedupe_key) DO NOTHING
            RETURNING id,user_id,created_at
            """)
    List<Created> insertAllIfAbsent(UUID[] userIds, String channel, String category, String title, String message,
            String link, String metadata, String dedupeKey);

    /** Unread counts for many users, again with one array parameter. Users with nothing unread are left out. */
    @NativeQuery("""
            SELECT user_id,count(*) AS unread FROM notifications
            WHERE user_id = ANY(CAST(:userIds AS uuid[])) AND channel=:channel AND NOT is_read
            GROUP BY user_id
            """)
    List<Unread> countUnread(UUID[] userIds, String channel);

    interface Created {
        UUID getId();

        UUID getUserId();

        Instant getCreatedAt();
    }

    interface Unread {
        UUID getUserId();

        long getUnread();
    }

    Optional<Notification> findById(UUID id);

    Optional<Notification> findByIdAndUserId(UUID id, UUID userId);

    @Query("""
            select n from Notification n
            where n.userId = :userId and n.channel = :channel and (:unreadOnly = false or n.read = false)
            order by n.createdAt desc, n.id
            """)
    List<Notification> inbox(UUID userId, String channel, boolean unreadOnly, Limit limit);

    long countByUserIdAndChannelAndReadFalse(UUID userId, String channel);

    /**
     * One bulk update for every channel. It bypasses the persistence context, so pending changes are flushed first and
     * loaded notifications are detached afterwards rather than left with a stale read flag.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Notification n set n.read = true where n.userId = :userId and n.read = false")
    int markAllRead(UUID userId);
}
