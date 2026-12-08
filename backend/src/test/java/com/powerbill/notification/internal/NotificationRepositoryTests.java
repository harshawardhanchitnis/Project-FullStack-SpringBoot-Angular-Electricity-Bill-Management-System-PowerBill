package com.powerbill.notification.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.UUID;

import com.powerbill.TestDatabase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jpa.test.autoconfigure.TestEntityManager;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.Limit;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Runs the notification repository and inbox against the production database image (PostgreSQL 17 with TimescaleDB)
 * and the Flyway schema, never an in-memory database. Each test is one transaction, rolled back afterwards.
 *
 * <p>The table has no version column, so there is no optimistic-lock case: the only update sets the read flag to
 * {@code true}, which concurrent requests cannot lose.
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(NotificationInbox.class)
@ImportAutoConfiguration(JacksonAutoConfiguration.class)
class NotificationRepositoryTests {

    /** The inbox query as plain SQL, from the module's former JdbcClient store. */
    private static final String ORIGINAL_INBOX_SQL = """
            SELECT id FROM notifications WHERE user_id=? AND channel='IN_APP' AND (NOT ? OR NOT is_read)
            ORDER BY created_at DESC,id LIMIT ?
            """;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry config) {
        TestDatabase.register(config);
    }

    @Autowired NotificationRepository notifications;
    @Autowired NotificationInbox inbox;
    @Autowired TestEntityManager entities;
    @Autowired JdbcClient db;
    @Autowired PlatformTransactionManager transactions;

    private UUID user;

    @BeforeEach
    void createUser() {
        user = newUser();
    }

    @Test
    void insertsOnlyOncePerUserAndDedupeKey() {
        UUID first = UUID.randomUUID();
        assertThat(insert(first, user, "IN_APP", "bill-issued:42")).isEqualTo(1);
        assertThat(insert(UUID.randomUUID(), user, "IN_APP", "bill-issued:42")).isZero();
        assertThat(insert(UUID.randomUUID(), newUser(), "IN_APP", "bill-issued:42")).isEqualTo(1);
        // A missing dedupe key never conflicts: PostgreSQL treats NULLs in a unique constraint as distinct.
        assertThat(insert(UUID.randomUUID(), user, "IN_APP", null)).isEqualTo(1);
        assertThat(insert(UUID.randomUUID(), user, "IN_APP", null)).isEqualTo(1);
        assertThat(rows(user)).isEqualTo(3);

        var stored = notifications.findById(first).orElseThrow();
        assertThat(stored.userId()).isEqualTo(user);
        assertThat(stored.channel()).isEqualTo("IN_APP");
        assertThat(stored.dedupeKey()).isEqualTo("bill-issued:42");
        assertThat(stored.metadata()).containsExactly(Map.entry("billId", "42"));
        assertThat(stored.isRead()).isFalse();
        // created_at is the column default, now(): the start of the transaction this JdbcClient query also runs in.
        assertThat(stored.createdAt())
                .isEqualTo(db.sql("SELECT now()").query(OffsetDateTime.class).single().toInstant());
        assertThat(db.sql("SELECT metadata::text FROM notifications WHERE id=?").param(first).query(String.class)
                .single()).isEqualTo("{\"billId\": \"42\"}");

        var view = stored.view();
        assertThat(view.createdAt().getOffset()).isEqualTo(ZoneOffset.UTC);
        assertThat(view.createdAt().toInstant()).isEqualTo(stored.createdAt());
        assertThat(List.of(view.id(), view.category(), view.title(), view.message(), view.link(), view.isRead()))
                .containsExactly(first, "BILLING", "Your bill is ready", "Due soon.", "/app/bills", false);
    }

    @Test
    void listsTheInAppInboxLikeTheOriginalSql() {
        UUID oldest = UUID.randomUUID();
        UUID middle = UUID.randomUUID();
        UUID newest = UUID.randomUUID();
        insert(oldest, user, "IN_APP", "a");
        insert(middle, user, "IN_APP", "b");
        insert(newest, user, "IN_APP", "c");
        insert(UUID.randomUUID(), user, "EMAIL", "d");
        insert(UUID.randomUUID(), newUser(), "IN_APP", "e");
        age(oldest, 3);
        age(middle, 2);
        age(newest, 1);
        // Two more written in this transaction share created_at, so the ID decides their order.
        insert(UUID.randomUUID(), user, "IN_APP", "f");
        insert(UUID.randomUUID(), user, "IN_APP", "g");

        assertThat(ids(notifications.inbox(user, "IN_APP", false, Limit.of(10)))).hasSize(5)
                .endsWith(newest, middle, oldest).isEqualTo(original(user, false, 10));
        assertThat(ids(notifications.inbox(user, "IN_APP", false, Limit.of(4)))).isEqualTo(original(user, false, 4));

        db.sql("UPDATE notifications SET is_read=true WHERE id=?").param(newest).update();
        assertThat(ids(notifications.inbox(user, "IN_APP", true, Limit.of(10)))).hasSize(4).doesNotContain(newest)
                .isEqualTo(original(user, true, 10));
        assertThat(notifications.countByUserIdAndChannelAndReadFalse(user, "IN_APP")).isEqualTo(4);
        assertThat(notifications.findByIdAndUserId(newest, user)).isPresent();
        assertThat(notifications.findByIdAndUserId(newest, newUser())).isEmpty();
    }

    @Test
    void marksOneReadByDirtyCheckingAndTheRestInBulk() {
        var first = inbox.add(user, "BILLING", "Bill ready", "Due soon.", "/app/bills", Map.of("billId", "1"), "bill:1")
                .orElseThrow();
        assertThat(inbox.add(user, "BILLING", "Bill ready", "Due soon.", "/app/bills", Map.of("billId", "1"), "bill:1"))
                .isEmpty();
        inbox.add(user, "PAYMENT", "Payment received", "Thank you.", null, Map.of(), "payment:1").orElseThrow();
        insert(UUID.randomUUID(), user, "EMAIL", "email:1");
        assertThat(first.isRead()).isFalse();
        assertThat(first.createdAt()).isNotNull();
        assertThat(inbox.unread(user)).isEqualTo(2);

        assertThat(inbox.markRead(newUser(), first.id())).isEmpty();
        assertThat(inbox.markRead(user, UUID.randomUUID())).isEmpty();
        assertThat(inbox.markRead(user, first.id())).isEqualTo(OptionalInt.of(1));
        // The entity change was flushed before the count, so plain SQL on the same connection already sees it.
        assertThat(isRead(first.id())).isTrue();
        assertThat(inbox.markRead(user, first.id())).isEqualTo(OptionalInt.of(1));

        // The payment and the e-mail row. The bulk update clears the persistence context, so the list below is not
        // served from entities loaded before it.
        assertThat(inbox.markAllRead(user)).isEqualTo(2);
        var listed = inbox.inbox(user, false, 30);
        assertThat(listed.unread()).isZero();
        assertThat(listed.items()).hasSize(2).allMatch(NotificationView::isRead);
        assertThat(inbox.inbox(user, true, 30).items()).isEmpty();
    }

    @Test
    void sharesOneTransactionWithJdbcClient() {
        assertThat(transactions).isInstanceOf(JpaTransactionManager.class);
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
        // The user row from JdbcClient is not committed, yet the JPA insert's foreign key finds it: one connection.
        UUID id = UUID.randomUUID();
        assertThat(insert(id, user, "IN_APP", "shared")).isEqualTo(1);
        notifications.findById(id).orElseThrow().markRead();
        entities.flush();
        assertThat(isRead(id)).isTrue();
    }

    /** After every test's rollback, neither the JdbcClient rows nor the JPA rows remain. */
    @AfterTransaction
    void rolledBackTogether() {
        assertThat(db.sql("SELECT count(*) FROM users WHERE id=?").param(user).query(Integer.class).single()).isZero();
        assertThat(rows(user)).isZero();
    }

    private int insert(UUID id, UUID owner, String channel, String dedupeKey) {
        return notifications.insertIfAbsent(id, owner, channel, "BILLING", "Your bill is ready", "Due soon.",
                "/app/bills", "{\"billId\":\"42\"}", dedupeKey);
    }

    private UUID newUser() {
        UUID id = UUID.randomUUID();
        db.sql("""
                INSERT INTO users(id,email,password_hash,full_name,mobile_number,role)
                VALUES (?,?,'not-a-hash','Test Customer','9000000000','CUSTOMER')
                """).params(id, id + "@example.test").update();
        return id;
    }

    private void age(UUID id, int minutes) {
        db.sql("UPDATE notifications SET created_at=now()-make_interval(mins => ?) WHERE id=?").params(minutes, id)
                .update();
    }

    private List<UUID> original(UUID owner, boolean unreadOnly, int limit) {
        return db.sql(ORIGINAL_INBOX_SQL).params(owner, unreadOnly, limit).query(UUID.class).list();
    }

    private int rows(UUID owner) {
        return db.sql("SELECT count(*) FROM notifications WHERE user_id=?").param(owner).query(Integer.class).single();
    }

    private boolean isRead(UUID id) {
        return db.sql("SELECT is_read FROM notifications WHERE id=?").param(id).query(Boolean.class).single();
    }

    private static List<UUID> ids(List<Notification> list) {
        return list.stream().map(Notification::id).toList();
    }
}
