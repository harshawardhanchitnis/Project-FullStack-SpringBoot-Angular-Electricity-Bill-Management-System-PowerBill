package com.powerbill.identity.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

import com.powerbill.audit.AuditAction;
import com.powerbill.common.RequestContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Answers;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.server.ResponseStatusException;

/** The rules a super admin meets when creating staff accounts and changing a user's role or status. */
@ExtendWith(MockitoExtension.class)
class StaffServiceTests {
    private static final RequestContext REQUEST = new RequestContext("staff-test", "127.0.0.1", "JUnit");
    private static final UUID ADMIN = UUID.randomUUID();

    @Mock JdbcClient db;
    @Mock(answer = Answers.RETURNS_SELF) JdbcClient.StatementSpec statement;
    @Mock JdbcClient.MappedQuerySpec<StaffService.UserRow> rows;
    @Mock IdentityStore store;
    @Mock PasswordEncoder passwords;
    @Mock ApplicationEventPublisher events;
    @Mock AuthStateCache states;
    StaffService staff;

    @BeforeEach
    void setUp() {
        staff = new StaffService(db, store, passwords, events, states);
    }

    @Test
    void creatingStaffWithADemoAddressIsRejected() {
        var input = newStaff("  Someone@DEMO.powerbill.invalid ");

        assertThatThrownBy(() -> staff.create(input, ADMIN, REQUEST))
                .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                    assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(error.getReason()).isEqualTo("Use a non-demo email address.");
                });
        verifyNoInteractions(store, events);
    }

    @Test
    void creatingStaffWithATakenAddressIsAConflict() {
        when(passwords.encode("a-long-temporary-secret")).thenReturn("hashed");
        when(store.insert(any(), eq("agent@example.test"), eq("hashed"), eq("Asha Agent"), eq("9876543210"),
                eq("SUPPORT_AGENT"), eq(true))).thenReturn(false);

        assertThatThrownBy(() -> staff.create(newStaff(" Agent@Example.test "), ADMIN, REQUEST))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        verifyNoInteractions(events);
    }

    @Test
    void creatingStaffStoresAVerifiedAccountAndAuditsIt() {
        when(passwords.encode("a-long-temporary-secret")).thenReturn("hashed");
        when(store.insert(any(), eq("agent@example.test"), eq("hashed"), eq("Asha Agent"), eq("9876543210"),
                eq("SUPPORT_AGENT"), eq(true))).thenReturn(true);
        var created = row(UUID.randomUUID(), "SUPPORT_AGENT", "ACTIVE", 0);
        returnsRow(created);

        assertThat(staff.create(newStaff("agent@example.test"), ADMIN, REQUEST)).isEqualTo(created);
        assertThat(auditedAction()).isEqualTo("STAFF_CREATED");
    }

    @Test
    void adminsCannotChangeTheirOwnAccess() {
        assertThatThrownBy(() -> staff.change(ADMIN, change("BILLING_OFFICER", null, 0), ADMIN, REQUEST))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        verifyNoInteractions(store, db);
    }

    @Test
    void changingAnUnknownUserIsNotFound() {
        UUID id = UUID.randomUUID();
        when(store.byId(id, true)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> staff.change(id, change(null, "DISABLED", 0), ADMIN, REQUEST))
                .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                    assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(error.getReason()).isEqualTo("User was not found.");
                });
    }

    @Test
    void changingAUserWithAStaleSessionVersionIsAConflict() {
        UUID id = UUID.randomUUID();
        when(store.byId(id, true)).thenReturn(Optional.of(user(id, "SUPPORT_AGENT", 4)));

        assertThatThrownBy(() -> staff.change(id, change(null, "DISABLED", 3), ADMIN, REQUEST))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getReason()).isEqualTo("The user changed. Reload and try again."));
        verifyNoInteractions(db, states);
    }

    @Test
    void customersCannotBeGivenAStaffRole() {
        UUID id = UUID.randomUUID();
        when(store.byId(id, true)).thenReturn(Optional.of(user(id, "CUSTOMER", 1)));

        assertThatThrownBy(() -> staff.change(id, change("SUPPORT_AGENT", null, 1), ADMIN, REQUEST))
                .isInstanceOfSatisfying(ResponseStatusException.class, error -> assertThat(error.getReason())
                        .isEqualTo("Customer accounts cannot be given staff roles."));
        verifyNoInteractions(db, states);
    }

    @Test
    void disablingACustomerKeepsTheirRoleAndEndsTheirSessions() {
        UUID id = UUID.randomUUID();
        when(store.byId(id, true)).thenReturn(Optional.of(user(id, "CUSTOMER", 1)));
        var changed = row(id, "CUSTOMER", "DISABLED", 2);
        returnsRow(changed);

        assertThat(staff.change(id, change(null, "DISABLED", 1), ADMIN, REQUEST)).isEqualTo(changed);

        verify(statement).params("CUSTOMER", "DISABLED", id);
        verify(states).evictUser(id);
        assertThat(auditedAction()).isEqualTo("USER_ACCESS_CHANGED");
    }

    @Test
    void changingOnlyTheRoleKeepsTheCurrentStatus() {
        UUID id = UUID.randomUUID();
        when(store.byId(id, true)).thenReturn(Optional.of(user(id, "SUPPORT_AGENT", 5)));
        returnsRow(row(id, "FIELD_ENGINEER", "ACTIVE", 6));

        staff.change(id, change("FIELD_ENGINEER", null, 5), ADMIN, REQUEST);

        verify(statement).params("FIELD_ENGINEER", "ACTIVE", id);
        verify(states).evictUser(id);
    }

    private void returnsRow(StaffService.UserRow row) {
        when(db.sql(anyString())).thenReturn(statement);
        when(statement.query(StaffService.UserRow.class)).thenReturn(rows);
        when(rows.single()).thenReturn(row);
    }

    private String auditedAction() {
        ArgumentCaptor<Object> event = ArgumentCaptor.forClass(Object.class);
        verify(events).publishEvent(event.capture());
        return ((AuditAction) event.getValue()).action();
    }

    private static StaffController.NewStaff newStaff(String email) {
        return new StaffController.NewStaff(email, " Asha Agent ", "9876543210", "SUPPORT_AGENT",
                "a-long-temporary-secret");
    }

    private static StaffController.StaffChange change(String role, String status, int sessionVersion) {
        return new StaffController.StaffChange(role, status, sessionVersion);
    }

    private static IdentityStore.User user(UUID id, String role, int sessionVersion) {
        return new IdentityStore.User(id, "user@example.test", "hash", "Some User", "9876543210", role, "ACTIVE",
                true, 0, null, sessionVersion, "SYSTEM", true);
    }

    private static StaffService.UserRow row(UUID id, String role, String status, int sessionVersion) {
        return new StaffService.UserRow(id, "user@example.test", "Some User", "9876543210", role, status, true,
                sessionVersion, OffsetDateTime.parse("2026-01-15T10:00:00Z"));
    }
}
