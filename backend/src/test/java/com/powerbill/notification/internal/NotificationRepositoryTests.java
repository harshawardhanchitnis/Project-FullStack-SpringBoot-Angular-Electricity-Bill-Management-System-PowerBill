package com.powerbill.notification.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.UUID;

import com.powerbill.TestDatabase;
import com.powerbill.consumer.AccountDirectory;
import com.powerbill.support.SupportEvents;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jpa.test.autoconfigure.TestEntityManager;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Limit;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs the notification repository and inbox against the production database image (PostgreSQL 17 with TimescaleDB)
 * and the Flyway schema, never an in-memory database. Each test is one transaction, rolled back afterwards, except the
 * outage listener's, which commit and roll back themselves and delete their rows.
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

    private final List<UUID> users = new ArrayList<>();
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

    @Test
    void addsOneRowPerUserInChunksAndSkipsThoseWhoHaveIt() {
        var many = newUsers(NotificationInbox.CHUNK * 2 + 5);
        UUID existing = many.get(0);
        UUID alsoUnread = many.get(1);
        assertThat(insert(UUID.randomUUID(), existing, "IN_APP", "outage:1")).isEqualTo(1);
        // Unread rows count, whatever their key; read rows and other channels do not.
        insert(UUID.randomUUID(), alsoUnread, "IN_APP", "bill:1");
        insert(UUID.randomUUID(), alsoUnread, "IN_APP", "bill:2");
        insert(UUID.randomUUID(), alsoUnread, "EMAIL", "bill:3");
        db.sql("UPDATE notifications SET is_read=true WHERE user_id=? AND dedupe_key='bill:2'").param(alsoUnread)
                .update();

        var requested = new ArrayList<>(many);
        requested.add(alsoUnread);
        var added = addOutage(requested);
        assertThat(added).extracting(NotificationFanout.Message::userId)
                .containsExactlyElementsOf(many.stream().skip(1).sorted().toList());
        assertThat(added).allSatisfy(message ->
                assertThat(message.unread()).isEqualTo(message.userId().equals(alsoUnread) ? 2 : 1));

        // What is pushed live is exactly the stored row, and matches a notification added on its own.
        entities.clear();
        for (var message : List.of(added.getFirst(), added.getLast())) {
            var stored = notifications.findByIdAndUserId(message.notification().id(), message.userId()).orElseThrow();
            assertThat(message.notification()).isEqualTo(stored.view());
            assertThat(stored.channel()).isEqualTo("IN_APP");
            assertThat(stored.dedupeKey()).isEqualTo("outage:1");
            assertThat(stored.metadata()).containsExactly(Map.entry("incidentId", "1"));
            assertThat(stored.createdAt())
                    .isEqualTo(db.sql("SELECT now()").query(OffsetDateTime.class).single().toInstant());
        }
        var single = inbox.add(user, "OUTAGE", "Feeder trip", "Status: investigating.", "/app/support",
                Map.of("incidentId", "1"), "outage:1").orElseThrow();
        assertThat(added.getFirst().notification()).usingRecursiveComparison().ignoringFields("id").isEqualTo(single);

        assertThat(addOutage(many)).isEmpty();
        assertThat(rows(existing)).isEqualTo(1);
        assertThat(rows(alsoUnread)).isEqualTo(4);
        assertThat(addOutage(List.of())).isEmpty();
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void pushesAnOutageOnlyAfterCommitAndOnlyForNewRows() {
        var fanout = mock(NotificationFanout.class);
        var accounts = mock(AccountDirectory.class);
        var service = service(fanout, accounts);
        var event = outage("Feeder trip ".repeat(20));
        UUID second = newUser();
        when(accounts.usersInPincodes(List.of("411001"))).thenReturn(List.of(user), List.of(user, second),
                List.of(user, second), List.of());
        var transaction = new TransactionTemplate(transactions);

        transaction.executeWithoutResult(status -> {
            service.on(event);
            assertThat(rows(user)).isEqualTo(1);
            verifyNoInteractions(fanout);
        });
        transaction.executeWithoutResult(status -> service.on(event));
        // Redelivered to the same customers, then with nobody in the area.
        transaction.executeWithoutResult(status -> service.on(event));
        transaction.executeWithoutResult(status -> service.on(event));

        ArgumentCaptor<List<NotificationFanout.Message>> pushed = ArgumentCaptor.captor();
        verify(fanout, times(2)).publishAll(pushed.capture());
        verifyNoMoreInteractions(fanout);
        assertThat(pushed.getAllValues()).extracting(batch -> batch.stream()
                .map(NotificationFanout.Message::userId).toList()).containsExactly(List.of(user), List.of(second));
        var listed = inbox.inbox(user, false, 10);
        assertThat(listed.unread()).isEqualTo(1);
        assertThat(listed.items()).containsExactly(pushed.getAllValues().getFirst().getFirst().notification());
        assertThat(listed.items().getFirst().title()).hasSize(160).startsWith("Feeder trip").endsWith("…");
        assertThat(listed.items().getFirst().message()).isEqualTo("Status: crew dispatched.");
        assertThat(db.sql("SELECT dedupe_key FROM notifications WHERE user_id=?").param(user).query(String.class)
                .single()).isEqualTo("outage:" + event.incidentId() + ":CREW_DISPATCHED");
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void aFailedOutageListenerLeavesNoRowsAndPushesNothing() {
        var fanout = mock(NotificationFanout.class);
        var accounts = mock(AccountDirectory.class);
        var service = service(fanout, accounts);
        // The last user in ID order does not exist, so the second chunk fails after the first was written.
        var recipients = new ArrayList<>(newUsers(NotificationInbox.CHUNK));
        recipients.add(new UUID(Long.MAX_VALUE, Long.MAX_VALUE));
        when(accounts.usersInPincodes(any())).thenReturn(recipients);
        var transaction = new TransactionTemplate(transactions);

        assertThatThrownBy(() -> transaction.executeWithoutResult(status -> service.on(outage("Feeder trip"))))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(db.sql("SELECT count(*) FROM notifications WHERE user_id IN (:users)").param("users", users)
                .query(Integer.class).single()).isZero();
        verifyNoInteractions(fanout);
    }

    /** Tests that run without the class's transaction commit their rows, so those are deleted here. */
    @AfterEach
    void deleteCommittedRows() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            db.sql("DELETE FROM notifications WHERE user_id IN (:users)").param("users", users).update();
            db.sql("DELETE FROM users WHERE id IN (:users)").param("users", users).update();
        }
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

    private List<NotificationFanout.Message> addOutage(List<UUID> recipients) {
        return inbox.addAll(recipients, "OUTAGE", "Feeder trip", "Status: investigating.", "/app/support",
                Map.of("incidentId", "1"), "outage:1");
    }

    private NotificationService service(NotificationFanout fanout, AccountDirectory accounts) {
        return new NotificationService(inbox, fanout, accounts, null, null, null, "from@example.test",
                "http://localhost");
    }

    private static SupportEvents.OutageChanged outage(String title) {
        return new SupportEvents.OutageChanged(UUID.randomUUID(), "OUT-1", title, "UNPLANNED", "CREW_DISPATCHED",
                List.of("411001"), null, true);
    }

    private UUID newUser() {
        return newUsers(1).getFirst();
    }

    private List<UUID> newUsers(int count) {
        var ids = db.sql("""
                INSERT INTO users(id,email,password_hash,full_name,mobile_number,role)
                SELECT id,id || '@example.test','not-a-hash','Test Customer','9000000000','CUSTOMER'
                FROM (SELECT gen_random_uuid() AS id FROM generate_series(1,?)) AS ids RETURNING id
                """).param(count).query(UUID.class).list();
        users.addAll(ids);
        return ids;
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
